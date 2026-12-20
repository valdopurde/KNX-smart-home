package ee.knx.service.finetune;

import ee.knx.baos.BaosRestClient;
import ee.knx.json.JsonMap;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.PeriodicDiskFlusher;
import ee.knx.service.SettingsStore;
import ee.knx.service.timer.WeeklySchedule;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.weather.WeatherClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HeatingFinetuneServiceTest {

    private static final ZoneId TALLINN = ZoneId.of("Europe/Tallinn");

    @Test
    void fullMultiDayLifecycleTrainsAt0530TracksOffsetRespectsExcludeAndMinimalDiskWrites(@TempDir Path dir)
            throws Exception {
        Path settingsFile = dir.resolve("knx-settings.json");
        Path stateFile = dir.resolve("knx-finetune-state.json");
        Path historyFile = dir.resolve("knx-finetune-history.jsonl");

        SettingsStore settingsStore = new SettingsStore(settingsFile, true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(stateFile, historyFile, true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.2);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP, 19.5);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        AtomicReference<ValloxProtocol.ValloxData> valloxRef = new AtomicReference<>(valloxData(2.0, 38));
        AtomicReference<WeatherClient.WeatherBundle> weatherRef = new AtomicReference<>();
        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 10, 45),
                timer(6, 5, 24.0, 6, 0),
                timer(7, 5, 22.0, 22, 0)
        );

        HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weatherRef.get(),
                states, valloxRef::get, () -> timers, () -> {}, Clock.systemUTC(), TALLINN);
        service.loadFromStore();

        // Disabled by default
        assertFalse(service.status().enabled());
        assertFalse(service.status().waitingForCycle());

        // Turn ON for the first time -> Waiting for 05:30 cycle
        HeatingFinetuneService.FinetuneStatus enabledStatus = service.updateSettings(true, null, null);
        assertTrue(enabledStatus.enabled());
        assertTrue(enabledStatus.waitingForCycle());
        assertNull(enabledStatus.predictedEndTime());
        assertEquals(20.8, enabledStatus.targetTempC(), 0.001);

        // Day 1 at 05:30: initial prediction using physical priors
        LocalDate d1 = LocalDate.of(2026, 12, 20);
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 0.0, 80.0, 1.0),
                new WeatherClient.DayWeatherSummary(d1, 0.5, 78.0, 1.4)));
        Instant d1Morning = ZonedDateTime.of(d1, HeatingFinetuneService.CYCLE_TIME, TALLINN).toInstant();
        service.onMinuteSample(d1Morning, false);

        HeatingFinetuneService.FinetuneStatus d1Status = service.status();
        assertFalse(d1Status.waitingForCycle());
        assertEquals("2026-12-20", d1Status.predictionDate());
        assertNotNull(d1Status.predictedEndTime());
        assertEquals("10:45", d1Status.currentScheduledEndTime());
        assertTrue(finetuneStore.isDirty(), "05:30 cycle should mark store dirty");

        // Flush once via PeriodicDiskFlusher
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("heatingFinetune", finetuneStore);
            flusher.flushAllDirty();
            assertFalse(finetuneStore.isDirty());

            // Simulate 70 daytime minutes with Vallox outdoor temp = 2.0°C (vs Open-Meteo 0.5°C -> +1.5°C offset)
            for (int m = 1; m <= 70; m++) {
                service.onMinuteSample(d1Morning.plusSeconds(m * 60L), false);
            }
            assertFalse(finetuneStore.isDirty(),
                    "Intraday Vallox minute sampling must stay in RAM and NOT dirty disk");

            // Day 1 at 23:00: evening capture persists so overnight restarts never lose today's outcome
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 21.0);
            Instant d1Evening = ZonedDateTime.of(d1, HeatingFinetuneService.EVENING_CAPTURE_TIME, TALLINN).toInstant();
            service.onMinuteSample(d1Evening, false);
            assertTrue(finetuneStore.isDirty(), "23:00 capture should mark store dirty");
            flusher.flushAllDirty();

            // Day 2 at 05:30: trains on Day 1, updates Vallox offset to +1.5°C, predicts Day 2
            LocalDate d2 = d1.plusDays(1);
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.1);
            weatherRef.set(new WeatherClient.WeatherBundle(
                    new WeatherClient.DayWeatherSummary(d1, 0.5, 78.0, 1.4),
                    new WeatherClient.DayWeatherSummary(d2, -2.0, 82.0, 0.8)));
            Instant d2Morning = ZonedDateTime.of(d2, HeatingFinetuneService.CYCLE_TIME, TALLINN).toInstant();
            service.onMinuteSample(d2Morning, false);
            flusher.flushAllDirty();

            HeatingFinetuneService.FinetuneStatus d2Status = service.status();
            assertEquals(1, d2Status.trainedDays());
            assertEquals(0, d2Status.excludedDays());
            assertEquals(1.5, d2Status.valloxOffsetC(), 0.01);
            assertEquals(1, d2Status.valloxOffsetSamples());
            assertEquals(-0.5, d2Status.calibratedOutTempC(), 0.05); // -2.0 forecast + 1.5 offset

            // Changing targetTempC immediately updates today's prediction
            int beforeEndMin = d2Status.predictedEndMin();
            HeatingFinetuneService.FinetuneStatus warmerTarget = service.updateSettings(null, 22.0, null);
            assertEquals(22.0, warmerTarget.targetTempC(), 0.001);
            assertTrue(warmerTarget.predictedEndMin() >= beforeEndMin,
                    "Higher target temp should not shorten predicted heating end time");

            // Press Exclude today on Day 2
            HeatingFinetuneService.FinetuneStatus excludedStatus = service.updateSettings(null, null, true);
            assertTrue(excludedStatus.excludeCurrentDay());
            for (int m = 1; m <= 70; m++) {
                valloxRef.set(valloxData(9.0, 40)); // bogus high Vallox temp on excluded day
                service.onMinuteSample(d2Morning.plusSeconds(m * 60L), false);
            }
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 22.8);
            service.onMinuteSample(
                    ZonedDateTime.of(d2, HeatingFinetuneService.EVENING_CAPTURE_TIME, TALLINN).toInstant(), false);

            // Day 3 at 05:30: Day 2 must be recorded as excluded, NOT trained, NOT corrupting offset!
            LocalDate d3 = d2.plusDays(1);
            weatherRef.set(new WeatherClient.WeatherBundle(
                    new WeatherClient.DayWeatherSummary(d2, -2.0, 82.0, 0.8),
                    new WeatherClient.DayWeatherSummary(d3, -1.0, 80.0, 1.2)));
            service.onMinuteSample(
                    ZonedDateTime.of(d3, HeatingFinetuneService.CYCLE_TIME, TALLINN).toInstant(), false);
            flusher.flushAllDirty();

            HeatingFinetuneService.FinetuneStatus d3Status = service.status();
            assertFalse(d3Status.excludeCurrentDay(), "Exclude flag must reset at next 05:30 cycle");
            assertEquals(1, d3Status.trainedDays(), "Excluded day must not increase trainedDays");
            assertEquals(1, d3Status.excludedDays());
            assertEquals(1.5, d3Status.valloxOffsetC(), 0.01, "Excluded day must not corrupt Vallox offset");
        }

        // Verify persistence round-trip on restart
        assertTrue(Files.exists(historyFile));
        assertEquals(2, Files.readAllLines(historyFile).size(), "Should have 2 NDJSON lines (1 clean + 1 excluded)");
        HeatingFinetuneStore reloadedStore = new HeatingFinetuneStore(stateFile, historyFile, true);
        HeatingFinetuneService reloaded = new HeatingFinetuneService(
                new SettingsStore(settingsFile, true), reloadedStore, (today, z) -> weatherRef.get(),
                states, valloxRef::get, () -> timers, () -> {}, Clock.systemUTC(), TALLINN);
        reloaded.loadFromStore();
        assertTrue(reloaded.isEnabled());
        assertEquals(22.0, reloaded.targetTempC(), 0.001);
        assertEquals(1, reloaded.status().trainedDays());
        assertEquals(1, reloaded.status().excludedDays());
        assertEquals(1.5, reloaded.status().valloxOffsetC(), 0.01);
        assertEquals("2026-12-22", reloaded.status().predictionDate());
    }

    private static void setGa(Map<String, GaValueState> states, String ga, Object val) {
        GaValueState st = states.computeIfAbsent(ga, k -> new GaValueState());
        st.update(val, "test", "test");
    }

    private static BaosRestClient.BaosTimer timer(int id, int dpId, double temp, int hour, int minute) {
        return new BaosRestClient.BaosTimer(
                id, "T" + id, true, "cron", "", WeeklySchedule.ORDERED_DAYS,
                hour, minute, 0, null, dpId, temp, JsonMap.EMPTY);
    }

    private static ValloxProtocol.ValloxData valloxData(double outdoorTempC, int rhPct) {
        return new ValloxProtocol.ValloxData(
                ValloxProtocol.STATE_HOME,
                0, 0, 0,
                ValloxProtocol.CELL_HEAT_RECOVERY,
                40,
                21.0, 6.0, outdoorTempC, 17.0, 18.0,
                rhPct,
                40, 25, 70,
                16.0, 14.0, 16.0,
                12.0, 80, 60,
                true,
                70, 50, 15,
                0, 0,
                120, 180, 0,
                null, null,
                false, 0, List.of(),
                Instant.now()
        );
    }
}
