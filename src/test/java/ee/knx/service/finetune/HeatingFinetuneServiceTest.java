package ee.knx.service.finetune;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.PeriodicDiskFlusher;
import ee.knx.service.SettingsStore;
import ee.knx.service.timer.WeeklySchedule;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.weather.WeatherClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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
        HeatingFinetuneModels.FinetuneStatus enabledStatus =
                service.applySettings(HeatingFinetuneService.SettingsPatch.enabled(true));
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

        HeatingFinetuneModels.FinetuneStatus d1Status = service.status();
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

            HeatingFinetuneModels.FinetuneStatus d2Status = service.status();
            assertEquals(1, d2Status.trainedDays());
            assertEquals(0, d2Status.excludedDays());
            assertEquals(1.5, d2Status.valloxOffsetC(), 0.01);
            assertEquals(1, d2Status.valloxOffsetSamples());
            assertEquals(-0.5, d2Status.calibratedOutTempC(), 0.05); // -2.0 forecast + 1.5 offset

            // Changing targetTempC immediately updates today's prediction
            int beforeEndMin = d2Status.predictedEndMin();
            HeatingFinetuneModels.FinetuneStatus warmerTarget =
                    service.applySettings(HeatingFinetuneService.SettingsPatch.targetTempC(22.0));
            assertEquals(22.0, warmerTarget.targetTempC(), 0.001);
            assertTrue(warmerTarget.predictedEndMin() >= beforeEndMin,
                    "Higher target temp should not shorten predicted heating end time");

            // Press Exclude today on Day 2
            HeatingFinetuneModels.FinetuneStatus excludedStatus =
                    service.applySettings(HeatingFinetuneService.SettingsPatch.excludeCurrentDay(true));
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

            HeatingFinetuneModels.FinetuneStatus d3Status = service.status();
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

    @Test
    void persistsFloatingPointValuesRoundedToFourDecimalPlaces(@TempDir Path dir) throws Exception {
        Path stateFile = dir.resolve("knx-finetune-state.json");
        Path historyFile = dir.resolve("knx-finetune-history.jsonl");
        HeatingFinetuneStore store = new HeatingFinetuneStore(stateFile, historyFile, true);

        HeatingFinetuneModels.DailyRecord rec = new HeatingFinetuneModels.DailyRecord(
                "2026-12-20",
                20.23456, 21.12994, 20.8,
                645, 1.4783333333333268, 35.02966666666669,
                3.111111, 3.865714285714285, 3.111111, 0.754603,
                95.71428571428571, 38.444, 0.011399999999999999,
                620, 22.140191428571427, false
        );
        HeatingFinetuneModels.ActiveDayState active = new HeatingFinetuneModels.ActiveDayState(
                "2026-12-21",
                new HeatingFinetuneModels.MorningReadings(20.81234, 22.22346, 19.55671, 39.12349),
                new HeatingFinetuneModels.ValloxOutdoorAccumulator(142.333333, 40),
                new HeatingFinetuneModels.ForecastSnapshot(
                        3.865714285714285, 95.71428571428571, 0.011399999999999999),
                new HeatingFinetuneModels.DayPlan(
                        620, 22.140191428571427, 645, 1.4783333333333268, 35.02966666666669),
                new HeatingFinetuneModels.EveningSnapshot(
                        21.00612, 645, 1.4783333333333268, 35.02966666666669)
        );
        HeatingFinetuneModels.PredictionState pred = new HeatingFinetuneModels.PredictionState(
                "2026-12-21",
                620, "10:20", 645, "10:45", -25,
                20.81234, 3.865714285714285, 4.620317, 0.754603,
                95.71428571428571, 39.12349, 0.011399999999999999, 20.8,
                "2026-12-21T03:30:00Z"
        );

        store.commitDailyCycle(rec, 0.754603, 1, "2026-12-21", active, pred);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("heatingFinetune", store);
            flusher.flushAllDirty();
        }

        String stateJson = Files.readString(stateFile);
        String historyLine = Files.readString(historyFile).trim();

        // Exclude quoted string values (e.g. ISO timestamp "savedAt") when checking numeric precision
        java.util.regex.Pattern quotedStrings = java.util.regex.Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"");
        java.util.regex.Pattern overFourDecimals = java.util.regex.Pattern.compile("\\d+\\.\\d{5,}");
        String stateNumbersOnly = quotedStrings.matcher(stateJson).replaceAll("\"\"");
        String historyNumbersOnly = quotedStrings.matcher(historyLine).replaceAll("\"\"");
        assertFalse(overFourDecimals.matcher(stateNumbersOnly).find(),
                "Expected <= 4 decimal places in state JSON: " + stateJson);
        assertFalse(overFourDecimals.matcher(historyNumbersOnly).find(),
                "Expected <= 4 decimal places in history JSONL: " + historyLine);

        assertTrue(stateJson.contains("\"forecastOutTempC\":3.8657"), stateJson);
        assertTrue(stateJson.contains("\"forecastOutRhPct\":95.7143"), stateJson);
        assertTrue(stateJson.contains("\"forecastSolarSouthKwh\":0.0114"), stateJson);
        assertTrue(stateJson.contains("\"elutubaArea\":1.4783"), stateJson);
        assertTrue(stateJson.contains("\"otherArea\":35.0297"), stateJson);
        assertTrue(stateJson.contains("\"predictedEndTempC\":22.1402"), stateJson);
        assertTrue(stateJson.contains("\"valloxOffsetC\":0.7546"), stateJson);
    }

    @Test
    void markFlushedPreservesHistoryRecordsCommittedDuringInFlightFlush(@TempDir Path dir) throws Exception {
        Path stateFile = dir.resolve("knx-finetune-state.json");
        Path historyFile = dir.resolve("knx-finetune-history.jsonl");
        HeatingFinetuneStore store = new HeatingFinetuneStore(stateFile, historyFile, true);

        // 1. Store becomes dirty without any pending history append (e.g., flag/evening update)
        store.setExcludeCurrentDay(true);
        var flush1 = store.prepareWrite();
        assertNotNull(flush1);
        assertEquals(1, flush1.writes().size(), "First flush should only write stateFile");

        // 2. While flush1 is in flight, commitDailyCycle appends day1
        HeatingFinetuneModels.DailyRecord day1 = new HeatingFinetuneModels.DailyRecord(
                "2026-12-20", 20.5, 21.0, 20.8, 645, 5.0, 12.0,
                3.0, 3.0, 3.0, 0.0, 80.0, 40.0, 0.5, 620, 20.8, false
        );
        store.commitDailyCycle(day1, 0.0, 1, "2026-12-21", null, null);

        // 3. flush1 finishes -> must NOT clear day1 (which has revision > flush1.token())
        store.markFlushed(flush1.token());
        assertTrue(store.isDirty(), "Store must remain dirty with unpersisted day1 history");

        // 4. flush2 snapshots day1; while flush2 is in flight, day2 is committed
        var flush2 = store.prepareWrite();
        assertNotNull(flush2);
        assertEquals(2, flush2.writes().size(), "Second flush must include history append for day1");
        assertTrue(flush2.writes().get(0).content().contains("\"date\":\"2026-12-20\""));

        HeatingFinetuneModels.DailyRecord day2 = new HeatingFinetuneModels.DailyRecord(
                "2026-12-21", 20.6, 21.1, 20.8, 630, 4.8, 11.5,
                2.5, 2.5, 2.5, 0.0, 82.0, 41.0, 0.4, 615, 20.8, false
        );
        store.commitDailyCycle(day2, 0.0, 2, "2026-12-22", null, null);

        // Executing flush2 via markFlushed(flush2.token()) removes day1 but retains day2
        store.markFlushed(flush2.token());
        assertTrue(store.isDirty(), "Store must remain dirty with unpersisted day2 history");

        // 5. flush3 writes ONLY day2 (not duplicating day1)
        var flush3 = store.prepareWrite();
        assertNotNull(flush3);
        assertEquals(2, flush3.writes().size());
        assertFalse(flush3.writes().get(0).content().contains("\"date\":\"2026-12-20\""));
        assertTrue(flush3.writes().get(0).content().contains("\"date\":\"2026-12-21\""));

        store.markFlushed(flush3.token());
        assertFalse(store.isDirty(), "Store must be clean once all revisions are flushed");
    }

    @Test
    void vacationModeTransitionsClearStalePredictionPreventCorruptTrainingAndPredictFirstMorning(@TempDir Path dir)
            throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.3);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 10, 45),
                timer(6, 5, 24.0, 6, 0),
                timer(7, 5, 22.0, 22, 0)
        );
        AtomicReference<ValloxProtocol.ValloxData> valloxRef = new AtomicReference<>(valloxData(2.0, 38));
        AtomicReference<WeatherClient.WeatherBundle> weatherRef = new AtomicReference<>();
        AtomicBoolean failWeather = new AtomicBoolean(false);
        WeatherClient weatherClient = (today, z) -> {
            if (failWeather.get()) {
                throw new IOException("simulated offline");
            }
            return weatherRef.get();
        };

        HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, weatherClient,
                states, valloxRef::get, () -> timers, () -> {}, Clock.systemUTC(), TALLINN);
        service.loadFromStore();
        service.setEnabled(true);

        // --- Scenario A: Same-day Vacation (10:00 -> 20:00) discards unfinished day & clears stale prediction ---
        LocalDate d1 = LocalDate.of(2026, 12, 23);
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 0.0, 80.0, 1.0),
                new WeatherClient.DayWeatherSummary(d1, 0.5, 78.0, 1.4)));
        service.onMinuteSample(ZonedDateTime.of(d1, LocalTime.of(5, 30), TALLINN).toInstant(), false);
        assertNotNull(service.status().predictedEndTime());

        // Vacation starts at 10:00 -> disables Heating Finetune
        service.setEnabled(false);
        assertNull(service.status().predictedEndTime());

        // Vacation ends at 20:00 -> re-enables Heating Finetune: must show Waiting for 05:30 cycle (no stale pred)
        service.setEnabled(true);
        assertTrue(service.status().waitingForCycle());
        assertNull(service.status().predictedEndTime());

        // 23:00 on the same partial day must NOT capture a snapshot
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 18.2);
        service.onMinuteSample(ZonedDateTime.of(d1, LocalTime.of(23, 0), TALLINN).toInstant(), false);

        // Next morning (Dec 24 05:30): fresh prediction works immediately, Dec 23 partial day was NOT trained
        LocalDate d2 = d1.plusDays(1);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.4);
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1, 0.5, 78.0, 1.4),
                new WeatherClient.DayWeatherSummary(d2, 1.0, 80.0, 1.2)));
        service.onMinuteSample(ZonedDateTime.of(d2, LocalTime.of(5, 30), TALLINN).toInstant(), false);
        assertEquals(0, service.status().trainedDays(), "Same-day vacation day must not be trained");
        assertEquals("2026-12-24", service.status().predictionDate());
        assertNotNull(service.status().predictedEndTime());

        // --- Scenario B: Multi-day Vacation starting AFTER 23:00 preserves Dec 24 without mixing Dec 28 weather ---
        for (int m = 1; m <= 70; m++) {
            service.onMinuteSample(
                    ZonedDateTime.of(d2, LocalTime.of(5, 30), TALLINN).plusMinutes(m).toInstant(), false);
        }
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.9);
        service.onMinuteSample(ZonedDateTime.of(d2, LocalTime.of(23, 0), TALLINN).toInstant(), false);

        // Vacation starts at 23:30 on Dec 24, ends Dec 28 at 08:00 AM (inside 05:45-11:00!)
        service.setEnabled(false);
        LocalDate dReturn = LocalDate.of(2026, 12, 28);
        service.setEnabled(true);
        assertTrue(service.status().waitingForCycle());

        // --- Scenario C: Re-enabling at 08:00 AM must NOT fire a late "05:30" cycle ---
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(dReturn.minusDays(1), -10.0, 90.0, 0.1),
                new WeatherClient.DayWeatherSummary(dReturn, -9.0, 88.0, 0.2)));
        service.onMinuteSample(ZonedDateTime.of(dReturn, LocalTime.of(8, 1), TALLINN).toInstant(), false);
        assertTrue(service.status().waitingForCycle(),
                "Enabling at 08:00 must wait for next 05:30 instead of firing a late cycle");
        assertNull(service.status().predictedEndTime());

        // First real morning back (Dec 29 05:30): weather.yesterday is Dec 28 (-9.0°C), NOT Dec 24 (1.0°C)!
        LocalDate dFirstMorning = dReturn.plusDays(1);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.2);
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(dReturn, -9.0, 88.0, 0.2),
                new WeatherClient.DayWeatherSummary(dFirstMorning, -4.0, 82.0, 0.6)));
        service.onMinuteSample(ZonedDateTime.of(dFirstMorning, LocalTime.of(5, 30), TALLINN).toInstant(), false);

        HeatingFinetuneModels.FinetuneStatus firstMorningStatus = service.status();
        assertFalse(firstMorningStatus.waitingForCycle());
        assertEquals("2026-12-29", firstMorningStatus.predictionDate());
        assertNotNull(firstMorningStatus.predictedEndTime());
        assertEquals(1, firstMorningStatus.trainedDays(), "Complete pre-vacation Dec 24 day should be trained");
        assertEquals(0, firstMorningStatus.valloxOffsetSamples(),
                "Must NOT update Vallox offset by comparing Dec 24 Vallox temp against Dec 28 Open-Meteo temp");
        assertEquals(0.0, firstMorningStatus.valloxOffsetC(), 0.001);

        // Verify Dec 24 record used Dec 24's own saved weather (1.0°C, 1.2 kWh), NOT Dec 28's (-9.0°C, 0.2 kWh)
        HeatingFinetuneModels.DailyRecord savedDec24 = finetuneStore.historySnapshot().get(0);
        assertEquals("2026-12-24", savedDec24.date());
        assertEquals(1.0, savedDec24.openMeteoOutTempC(), 0.01);
        assertEquals(1.2, savedDec24.solarSouthKwh(), 0.01);

        // --- Scenario D: Genuine 05:30 weather failure STILL retries at 06:00 using captured 05:30 temp ---
        LocalDate dRetry = dFirstMorning.plusDays(1);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.1);
        failWeather.set(true);
        service.onMinuteSample(ZonedDateTime.of(dRetry, LocalTime.of(5, 30), TALLINN).toInstant(), false);
        assertNotNull(service.status().lastError());

        // Room warms up to 21.2 by 06:00, weather recovers -> retry must succeed and keep 05:30's 20.1°C!
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 21.2);
        failWeather.set(false);
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(dFirstMorning, -4.0, 82.0, 0.6),
                new WeatherClient.DayWeatherSummary(dRetry, -2.0, 80.0, 0.9)));
        service.onMinuteSample(ZonedDateTime.of(dRetry, LocalTime.of(6, 0), TALLINN).toInstant(), false);
        assertNull(service.status().lastError());
        assertEquals("2026-12-30", service.status().predictionDate());
        assertEquals(20.1, service.status().startTempElutubaC(), 0.01);
    }

    @Test
    void controlModeSetsHomeAt0530SchedulesAwayCutoffTruncatesTrainingAreaAndHandlesManualModeSwitches(
            @TempDir Path dir) throws Exception {
        Path settingsFile = dir.resolve("settings.json");
        Path stateFile = dir.resolve("state.json");
        Path historyFile = dir.resolve("history.jsonl");
        SettingsStore settingsStore = new SettingsStore(settingsFile, true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(stateFile, historyFile, true);

        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.2);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, false); // Left Away from yesterday
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        // BAOS final setback extended to 15:00 as hardware safety ceiling for Control Mode
        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 15, 0),
                timer(6, 5, 24.0, 6, 0),
                timer(7, 5, 22.0, 22, 0)
        );
        AtomicReference<ValloxProtocol.ValloxData> valloxRef = new AtomicReference<>(valloxData(1.0, 40));
        AtomicReference<WeatherClient.WeatherBundle> weatherRef = new AtomicReference<>();
        List<String> modeWrites = new ArrayList<>();
        HeatingFinetuneService.RoomModeWriter modeWriter = (room, home) -> {
            modeWrites.add(room.id() + ":" + (home ? "HOME" : "AWAY"));
            setGa(states, GroupAddressRegistry.roomHomeGa(room), home);
        };

        LocalDate d1 = LocalDate.of(2026, 12, 24);
        AtomicReference<Instant> clockNow = new AtomicReference<>(
                ZonedDateTime.of(d1, LocalTime.of(5, 30), TALLINN).toInstant());
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return Clock.fixed(clockNow.get(), zone);
            }

            @Override
            public Instant instant() {
                return clockNow.get();
            }
        };

        HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weatherRef.get(),
                states, valloxRef::get, () -> timers, modeWriter, () -> {}, mutableClock, TALLINN);
        service.loadFromStore();

        // Enable Finetune + Control mode before 05:30 cycle
        HeatingFinetuneModels.FinetuneStatus enabledCtrl =
                service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));
        assertTrue(enabledCtrl.enabled());
        assertTrue(enabledCtrl.controlMode());
        assertTrue(enabledCtrl.waitingForCycle());

        // 05:29 runs (so 05:30:00 disk flusher immediately persists it): sets Elutuba HOME and arms cutoff (< 15:00)
        clockNow.set(ZonedDateTime.of(d1, LocalTime.of(5, 29), TALLINN).toInstant());
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 0.0, 80.0, 1.0),
                new WeatherClient.DayWeatherSummary(d1, 1.0, 80.0, 1.2)));
        service.onMinuteSample(clockNow.get(), false);

        HeatingFinetuneModels.FinetuneStatus morningStatus = service.status();
        assertEquals(List.of("elutuba:HOME"), modeWrites);
        assertTrue(Boolean.TRUE.equals(GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME)));
        assertNotNull(morningStatus.controlCutoffMin());
        int cutoffMin = morningStatus.controlCutoffMin();
        assertTrue(cutoffMin > 5 * 60 + 30 && cutoffMin < 15 * 60,
                "Expected cutoff between 05:30 and 15:00, got " + cutoffMin);
        assertFalse(morningStatus.controlCutoffTriggered());

        // 5 minutes before cutoff: stays HOME
        clockNow.set(ZonedDateTime.of(d1, LocalTime.of(cutoffMin / 60, cutoffMin % 60), TALLINN)
                .minusMinutes(5).toInstant());
        assertFalse(service.checkAndRunControlActions());
        assertEquals(List.of("elutuba:HOME"), modeWrites);

        // At exact cutoff minute: sets Elutuba AWAY
        clockNow.set(ZonedDateTime.of(d1, LocalTime.of(cutoffMin / 60, cutoffMin % 60), TALLINN).toInstant());
        assertTrue(service.checkAndRunControlActions());
        assertEquals(List.of("elutuba:HOME", "elutuba:AWAY"), modeWrites);
        assertTrue(service.status().controlCutoffTriggered());
        assertEquals(ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin), service.status().controlCutoffExecutedTime());

        // At 22:59 (so 23:00:00 disk flusher immediately persists it): records effective cutoffMin & truncated area
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.85);
        Instant d1Evening = ZonedDateTime.of(d1, LocalTime.of(22, 59), TALLINN).toInstant();
        clockNow.set(d1Evening);
        service.onMinuteSample(d1Evening, false);

        HeatingFinetuneModels.ActiveDayState afterEvening = finetuneStore.activeDay();
        assertNotNull(afterEvening);
        assertNotNull(afterEvening.evening());
        assertEquals(cutoffMin, afterEvening.evening().elutubaEndMin());
        ScheduleAreaCalculator.ElutubaSchedule fullSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, d1.getDayOfWeek(), 20.5);
        double truncatedArea = fullSched.scheduledAreaUpTo(20.2, cutoffMin);
        assertEquals(truncatedArea, afterEvening.evening().elutubaArea(), 0.001);
        assertTrue(afterEvening.evening().elutubaArea() < fullSched.scheduledArea(20.2),
                "Control mode truncated area must be strictly less than full 15:00 BAOS schedule area");

        // Switching Control -> Observe restores Elutuba HOME
        HeatingFinetuneModels.FinetuneStatus observeStatus =
                service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(false));
        assertFalse(observeStatus.controlMode());
        assertEquals(List.of("elutuba:HOME", "elutuba:AWAY", "elutuba:HOME"), modeWrites);
        assertTrue(Boolean.TRUE.equals(GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME)));

        // Day 2: run 05:30 in Observe mode, then switch Observe -> Control at 07:00 -> immediately arms today's cutoff
        LocalDate d2 = d1.plusDays(1);
        modeWrites.clear();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.3);
        clockNow.set(ZonedDateTime.of(d2, LocalTime.of(5, 30), TALLINN).toInstant());
        weatherRef.set(new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1, 1.0, 80.0, 1.2),
                new WeatherClient.DayWeatherSummary(d2, 0.5, 80.0, 1.0)));
        service.onMinuteSample(clockNow.get(), false);
        assertTrue(modeWrites.isEmpty(), "Observe mode must not write room modes at 05:30");
        assertNull(service.status().controlCutoffMin());

        // Flip to Control mode at 07:00 -> arms today's predicted cutoff immediately
        clockNow.set(ZonedDateTime.of(d2, LocalTime.of(7, 0), TALLINN).toInstant());
        HeatingFinetuneModels.FinetuneStatus armed =
                service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(true));
        assertTrue(armed.controlMode());
        assertEquals(armed.predictedEndMin(), armed.controlCutoffMin());
        assertFalse(armed.controlCutoffTriggered());

        // Verify controlMode persists across reload
        HeatingFinetuneService reloaded = new HeatingFinetuneService(
                new SettingsStore(settingsFile, true),
                new HeatingFinetuneStore(stateFile, historyFile, true),
                (today, z) -> weatherRef.get(),
                states, valloxRef::get, () -> timers, modeWriter, () -> {}, mutableClock, TALLINN);
        reloaded.loadFromStore();
        assertTrue(reloaded.isControlMode());
    }

    @Test
    void statusReflectsLiveElutubaLastTimerUpdatesImmediately(@TempDir Path dir) throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.1);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        AtomicReference<List<BaosRestClient.BaosTimer>> timersRef = new AtomicReference<>(List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 10, 45)
        ));
        LocalDate d1 = LocalDate.of(2026, 12, 26);
        WeatherClient.WeatherBundle weather = new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), -10.0, 80.0, 0.2),
                new WeatherClient.DayWeatherSummary(d1, -12.0, 80.0, 0.1));

        HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weather,
                states, () -> valloxData(-12.0, 35), timersRef::get,
                (room, home) -> setGa(states, GroupAddressRegistry.roomHomeGa(room), home),
                () -> {}, Clock.systemUTC(), TALLINN);
        service.loadFromStore();
        service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));
        service.onMinuteSample(ZonedDateTime.of(d1, LocalTime.of(5, 30), TALLINN).toInstant(), false);

        HeatingFinetuneModels.FinetuneStatus beforeEdit = service.status();
        assertEquals("10:45", beforeEdit.currentScheduledEndTime());
        assertTrue(beforeEdit.predictedEndMin() > beforeEdit.currentScheduledEndMin(),
                "Cold frost day should predict later than 10:45 timer");

        // User extends Elutuba's last BAOS timer to 15:00 -> status updates live so homepage warning clears
        timersRef.set(List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 15, 0)
        ));
        HeatingFinetuneModels.FinetuneStatus afterEdit = service.status();
        assertEquals("15:00", afterEdit.currentScheduledEndTime());
        assertEquals(15 * 60, afterEdit.currentScheduledEndMin());
        assertTrue(afterEdit.predictedEndMin() <= afterEdit.currentScheduledEndMin());
    }

    @Test
    void midFlightDisableDuringWeatherFetchSkipsKnxWriteAndStateCommit(@TempDir Path dir) throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.1);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, false);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, false);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 21.5, 5, 30),
                timer(2, 8, 20.0, 10, 45)
        );
        LocalDate d1 = LocalDate.of(2026, 12, 26);
        WeatherClient.WeatherBundle weather = new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 0.0, 80.0, 0.5),
                new WeatherClient.DayWeatherSummary(d1, -5.0, 80.0, 0.3));

        java.util.concurrent.CountDownLatch fetchEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowReturn = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch fetchExited = new java.util.concurrent.CountDownLatch(1);
        List<String> modeWrites = new java.util.concurrent.CopyOnWriteArrayList<>();

        WeatherClient blockingWeather = (today, z) -> {
            fetchEntered.countDown();
            try {
                assertTrue(allowReturn.await(5, java.util.concurrent.TimeUnit.SECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            try {
                return weather;
            } finally {
                fetchExited.countDown();
            }
        };

        HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, blockingWeather,
                states, () -> valloxData(-5.0, 38), () -> timers,
                (room, home) -> {
                    modeWrites.add(room.id() + ":" + (home ? "HOME" : "AWAY"));
                    setGa(states, GroupAddressRegistry.roomHomeGa(room), home);
                },
                () -> {}, Clock.systemUTC(), TALLINN);
        service.loadFromStore();
        service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));

        // Kick off async 05:29 cycle (blocks in weather fetch)
        service.onMinuteSample(ZonedDateTime.of(d1, LocalTime.of(5, 29), TALLINN).toInstant(), true);
        assertTrue(fetchEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // Disable Finetune (e.g. Vacation Mode start) while weather fetch is in flight
        service.setEnabled(false);
        allowReturn.countDown();
        assertTrue(fetchExited.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // Give the virtual thread a brief moment to run post-fetch checks and exit
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (modeWrites.isEmpty() && finetuneStore.activeDay() == null && finetuneStore.prediction() == null) {
                Thread.sleep(20);
                break;
            }
            Thread.sleep(10);
        }

        assertTrue(modeWrites.isEmpty(), "Disabled Finetune must not write Elutuba HOME/AWAY: " + modeWrites);
        assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));
        assertNull(finetuneStore.activeDay(), "Disabled Finetune must not commit activeDay");
        assertNull(finetuneStore.prediction(), "Disabled Finetune must not commit prediction");
        assertNull(service.status().lastError());
    }

    @Test
    void midFlightDisableDuringFailedWeatherFetchSkipsFallbackHomeWrite(@TempDir Path dir) throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.1);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, false);

        LocalDate d1 = LocalDate.of(2026, 12, 26);
        java.util.concurrent.CountDownLatch fetchEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowFail = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch fetchExited = new java.util.concurrent.CountDownLatch(1);
        List<String> modeWrites = new java.util.concurrent.CopyOnWriteArrayList<>();

        WeatherClient failingWeather = (today, z) -> {
            fetchEntered.countDown();
            try {
                assertTrue(allowFail.await(5, java.util.concurrent.TimeUnit.SECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                fetchExited.countDown();
            }
            throw new java.io.IOException("Simulated Open-Meteo timeout");
        };

        HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, failingWeather,
                states, () -> valloxData(-5.0, 38), List::of,
                (room, home) -> {
                    modeWrites.add(room.id() + ":" + (home ? "HOME" : "AWAY"));
                    setGa(states, GroupAddressRegistry.roomHomeGa(room), home);
                },
                () -> {}, Clock.systemUTC(), TALLINN);
        service.loadFromStore();
        service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));

        service.onMinuteSample(ZonedDateTime.of(d1, LocalTime.of(5, 29), TALLINN).toInstant(), true);
        assertTrue(fetchEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));

        service.setEnabled(false);
        allowFail.countDown();
        assertTrue(fetchExited.await(5, java.util.concurrent.TimeUnit.SECONDS));
        Thread.sleep(50);

        assertTrue(modeWrites.isEmpty(), "Disabled Finetune must not execute fallback Home write: " + modeWrites);
        assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));
        assertNull(service.status().lastError(), "Disabled Finetune must not record stale fetch error");
    }

    @Test
    void overnightAutoBoostDoesNotExcludeCompletedPreviousDay(@TempDir Path dir) throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.4);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 21.5, 5, 30),
                timer(2, 8, 20.0, 10, 45)
        );
        LocalDate d1 = LocalDate.of(2026, 12, 26);
        LocalDate d2 = d1.plusDays(1);
        AtomicReference<Instant> clockNow = new AtomicReference<>(
                ZonedDateTime.of(d1, LocalTime.of(5, 29), TALLINN).toInstant());
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return TALLINN; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return clockNow.get(); }
        };
        AtomicReference<WeatherClient.WeatherBundle> weatherRef = new AtomicReference<>(
                new WeatherClient.WeatherBundle(
                        new WeatherClient.DayWeatherSummary(d1.minusDays(1), 1.0, 80.0, 0.4),
                        new WeatherClient.DayWeatherSummary(d1, 0.5, 80.0, 0.5)));

        try (HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weatherRef.get(),
                states, () -> valloxData(0.5, 40), () -> timers,
                (room, home) -> setGa(states, GroupAddressRegistry.roomHomeGa(room), home),
                () -> {}, mutableClock, TALLINN)) {
            service.loadFromStore();
            service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(false));

            // Before first cycle (activeDay == null): Auto Boost does not exclude
            assertFalse(service.excludeCurrentDayForReason("Auto CO2 Boost"));

            // Day 1 05:29 cycle starts active window; 22:59 evening snapshot completes Day 1
            service.onMinuteSample(clockNow.get(), false);
            clockNow.set(ZonedDateTime.of(d1, LocalTime.of(22, 59), TALLINN).toInstant());
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 21.0);
            service.onMinuteSample(clockNow.get(), false);

            // Overnight Auto CO2 Boost at 23:30 (Day 1) and 02:15 (Day 2) must NOT exclude completed Day 1
            clockNow.set(ZonedDateTime.of(d1, LocalTime.of(23, 30), TALLINN).toInstant());
            assertFalse(service.excludeCurrentDayForReason("Auto CO2 Boost"));
            assertFalse(service.status().excludeCurrentDay());

            clockNow.set(ZonedDateTime.of(d2, LocalTime.of(2, 15), TALLINN).toInstant());
            assertFalse(service.excludeCurrentDayForReason("Auto CO2 Boost"));
            assertFalse(service.status().excludeCurrentDay());

            // Day 2 05:29 cycle finalizes Day 1 as INCLUDED (trainedDays == 1, excludedDays == 0)
            clockNow.set(ZonedDateTime.of(d2, LocalTime.of(5, 29), TALLINN).toInstant());
            weatherRef.set(new WeatherClient.WeatherBundle(
                    new WeatherClient.DayWeatherSummary(d1, 0.5, 80.0, 0.5),
                    new WeatherClient.DayWeatherSummary(d2, 0.0, 80.0, 0.6)));
            service.onMinuteSample(clockNow.get(), false);
            assertEquals(1, service.status().trainedDays());
            assertEquals(0, service.status().excludedDays());

            // Daytime Auto CO2 Boost at 14:00 during active Day 2 window DOES exclude Day 2
            clockNow.set(ZonedDateTime.of(d2, LocalTime.of(14, 0), TALLINN).toInstant());
            assertTrue(service.excludeCurrentDayForReason("Auto CO2 Boost"));
            assertTrue(service.status().excludeCurrentDay());
        }
    }

    @Test
    void disarmPreservesStoreOnKnxFailureRetainsExecutedCutoffForEveningAndManualDisableRestoresHome(
            @TempDir Path dir
    ) throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 22.0, 5, 30),
                timer(2, 8, 20.0, 15, 0)
        );
        LocalDate d1 = LocalDate.of(2026, 12, 26);
        AtomicReference<Instant> clockNow = new AtomicReference<>(
                ZonedDateTime.of(d1, LocalTime.of(5, 30), TALLINN).toInstant());
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return TALLINN; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return clockNow.get(); }
        };
        WeatherClient.WeatherBundle weather = new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 2.0, 75.0, 0.5),
                new WeatherClient.DayWeatherSummary(d1, 2.0, 75.0, 0.5));

        java.util.concurrent.atomic.AtomicBoolean failNextWrite = new java.util.concurrent.atomic.AtomicBoolean(false);
        try (HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weather,
                states, () -> valloxData(2.0, 40), () -> timers,
                (room, home) -> {
                    if (failNextWrite.compareAndSet(true, false)) {
                        throw new java.io.IOException("Simulated KNX write error");
                    }
                    setGa(states, GroupAddressRegistry.roomHomeGa(room), home);
                },
                () -> {}, mutableClock, TALLINN)) {
            service.loadFromStore();
            service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));
            service.onMinuteSample(clockNow.get(), false);

            Integer cutoffMin = service.status().controlCutoffMin();
            assertNotNull(cutoffMin);
            assertTrue(cutoffMin > 5 * 60 + 30 && cutoffMin < 15 * 60,
                    "Expected mid-day cutoff between 05:30 and 15:00, got " + cutoffMin);

            // Execute cutoff at cutoffMin -> Elutuba becomes Away
            clockNow.set(ZonedDateTime.of(d1, LocalTime.of(cutoffMin / 60, cutoffMin % 60), TALLINN).toInstant());
            assertTrue(service.checkAndRunControlActions());
            assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));

            // 1. Failing KNX write during Control -> Observe disarm must leave store cutoff intact
            failNextWrite.set(true);
            assertThrows(java.io.IOException.class,
                    () -> service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(false)));
            assertTrue(service.isControlMode());
            assertEquals(cutoffMin, finetuneStore.activeDay().control().cutoffMin());
            assertTrue(finetuneStore.activeDay().control().cutoffTriggered());

            // 2. Successful Control -> Observe disarm restores Home, clears pending cutoff,
            //    and retains executed cutoff so 22:59 snapshot logs actual heated end time
            service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(false));
            assertFalse(service.isControlMode());
            assertEquals(Boolean.TRUE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));
            assertNull(finetuneStore.activeDay().control().cutoffMin());
            assertEquals(cutoffMin, finetuneStore.activeDay().control().cutoffExecutedMin());

            clockNow.set(ZonedDateTime.of(d1, LocalTime.of(22, 59), TALLINN).toInstant());
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 21.0);
            service.onMinuteSample(clockNow.get(), false);
            assertNotNull(finetuneStore.activeDay().evening());
            assertEquals(cutoffMin, finetuneStore.activeDay().evening().elutubaEndMin(),
                    "Evening snapshot must record actual executed cutoff rather than full 15:00 BAOS schedule");

            // 3. Re-arm Control mode (now past cutoff -> Away), then test manual UI disable vs setEnabled(false)
            service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(true));
            assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));
            service.setEnabled(false); // Vacation Mode path: must NOT restore Home
            assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));

            // Re-enable, run Day 2 cycle + cutoff, then direct UI applySettings(enabled=false) MUST restore Home
            LocalDate d2 = d1.plusDays(1);
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.5);
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
            clockNow.set(ZonedDateTime.of(d2, LocalTime.of(5, 30), TALLINN).toInstant());
            service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));
            service.onMinuteSample(clockNow.get(), false);
            Integer d2Cutoff = service.status().controlCutoffMin();
            assertNotNull(d2Cutoff);
            clockNow.set(ZonedDateTime.of(d2, LocalTime.of(d2Cutoff / 60, d2Cutoff % 60), TALLINN).toInstant());
            assertTrue(service.checkAndRunControlActions());
            assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));

            service.applySettings(HeatingFinetuneService.SettingsPatch.enabled(false));
            assertFalse(service.isEnabled());
            assertEquals(Boolean.TRUE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME),
                    "Direct UI disable after Control Mode cutoff must restore Elutuba Home");
        }
    }

    @Test
    void updatePredictionForActiveDayPreservesConcurrentValloxEveningAndControlUpdates(@TempDir Path dir) {
        HeatingFinetuneStore store = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);
        HeatingFinetuneModels.ActiveDayState initial = new HeatingFinetuneModels.ActiveDayState(
                "2026-12-26",
                new HeatingFinetuneModels.MorningReadings(20.4, 22.0, 19.5, 40.0),
                new HeatingFinetuneModels.ValloxOutdoorAccumulator(10.0, 2),
                new HeatingFinetuneModels.ForecastSnapshot(2.0, 75.0, 0.5),
                new HeatingFinetuneModels.DayPlan(600, 20.8, 645, 5.0, 10.0),
                null,
                new HeatingFinetuneModels.ControlDayState(true, 600, null)
        );
        HeatingFinetuneModels.PredictionState initialPred = new HeatingFinetuneModels.PredictionState(
                "2026-12-26", 600, "10:00", 645, "10:45", -45,
                20.4, 2.0, 2.0, 0.0, 75.0, 40.0, 0.5, 20.8, "2026-12-26T03:30:00Z"
        );
        store.commitDailyCycle(null, null, null, "2026-12-26", initial, initialPred);

        // Concurrent mutations happen on the live activeDay: Vallox outdoor temp + Control cutoff + 22:59 snapshot
        store.accumulateValloxOutdoorTemp("2026-12-26", 3.5);
        store.updateControlState("2026-12-26", new HeatingFinetuneModels.ControlDayState(true, 600, 601));
        store.recordEveningSnapshot("2026-12-26", 21.1, 601, 4.2, 11.0);

        HeatingFinetuneModels.PredictionState recomputedPred = new HeatingFinetuneModels.PredictionState(
                "2026-12-26", 630, "10:30", 645, "10:45", -15,
                20.4, 2.0, 2.0, 0.0, 75.0, 40.0, 0.5, 21.2, "2026-12-26T12:00:00Z"
        );

        // Stale date is rejected without mutating store
        assertFalse(store.updatePredictionForActiveDay("2026-12-25", 630, 645, 11.0, true, recomputedPred));

        // Matching date patches prediction fields while preserving all concurrent mutations
        assertTrue(store.updatePredictionForActiveDay("2026-12-26", 630, 645, 11.0, true, recomputedPred));
        HeatingFinetuneModels.ActiveDayState after = store.activeDay();
        assertNotNull(after);
        assertEquals(630, after.plan().predictedEndMin());
        assertEquals(13.5, after.valloxOutdoor().sum(), 1e-6, "Vallox temp sum must be preserved");
        assertEquals(3, after.valloxOutdoor().count(), "Vallox temp count must be preserved");
        assertNotNull(after.evening());
        assertEquals(21.1, after.evening().tEndElutuba2300(), 1e-6, "Evening snapshot temp must be preserved");
        assertEquals(601, after.evening().elutubaEndMin(), "Evening snapshot end min must be preserved");
        assertEquals(4.2, after.evening().elutubaArea(), 1e-6, "Evening snapshot area must be preserved");
        assertTrue(after.control().cutoffTriggered(), "Executed cutoff flag must be preserved");
        assertEquals(600, after.control().cutoffMin(), "Triggered cutoff must not be overwritten");
        assertEquals(601, after.control().cutoffExecutedMin(), "Executed cutoff minute must be preserved");
    }

    @Test
    void finetuneStoreBlocksOverwriteAfterIoErrorAndHydratesExistingStateAndHistory(@TempDir Path dir)
            throws Exception {
        Path stateFile = dir.resolve("knx-finetune-state.json");
        Path historyFile = dir.resolve("knx-finetune-history.jsonl");

        // Seed valid state + history on disk
        HeatingFinetuneStore seeder = new HeatingFinetuneStore(stateFile, historyFile, true);
        HeatingFinetuneModels.DailyRecord existingRec = new HeatingFinetuneModels.DailyRecord(
                "2026-12-25", 20.2, 20.9, 20.8, 645, 5.0, 9.0,
                1.0, 0.5, 1.0, 0.5, 78.0, 39.0, 0.4, 640, 20.8, false);
        HeatingFinetuneModels.ActiveDayState existingActive = new HeatingFinetuneModels.ActiveDayState(
                "2026-12-26",
                new HeatingFinetuneModels.MorningReadings(20.4, 22.0, 19.5, 40.0),
                new HeatingFinetuneModels.ValloxOutdoorAccumulator(8.0, 4),
                new HeatingFinetuneModels.ForecastSnapshot(2.0, 75.0, 0.5),
                new HeatingFinetuneModels.DayPlan(615, 20.8, 645, 5.0, 10.0),
                null);
        seeder.commitDailyCycle(existingRec, 1.25, 7, "2026-12-26", existingActive, null);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("seeder", seeder);
            flusher.flushAllDirty();
        }
        byte[] savedStateBytes = java.nio.file.Files.readAllBytes(stateFile);
        byte[] savedHistBytes = java.nio.file.Files.readAllBytes(historyFile);

        // Replace stateFile with a directory to force IO_ERROR during startup loadFromDisk()
        java.nio.file.Files.delete(stateFile);
        java.nio.file.Files.createDirectory(stateFile);

        HeatingFinetuneStore store = new HeatingFinetuneStore(stateFile, historyFile, true);
        store.loadFromDisk();
        assertTrue(store.historySnapshot().isEmpty());
        assertEquals(0, store.valloxOffsetSamples());

        // Mutate a single flag in memory while unhydrated
        store.setExcludeCurrentDay(true);
        assertTrue(store.isDirty());

        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("finetune", store);
            // While stateFile still produces IO_ERROR, prepareWrite() must return null
            assertNull(store.prepareWrite());
            flusher.flushAllDirty();
            assertTrue(store.isDirty());
            assertTrue(java.nio.file.Files.isDirectory(stateFile));

            // Also verify IO_ERROR on historyFile blocks prepareWrite()
            java.nio.file.Files.delete(stateFile);
            java.nio.file.Files.write(stateFile, savedStateBytes);
            java.nio.file.Files.delete(historyFile);
            java.nio.file.Files.createDirectory(historyFile);
            assertNull(store.prepareWrite());

            // Restore historyFile -> prepareWrite() lazily loads & merges existing disk state/history
            java.nio.file.Files.delete(historyFile);
            java.nio.file.Files.write(historyFile, savedHistBytes);
            flusher.flushAllDirty();
            assertFalse(store.isDirty());
        }

        // Verify disk state and history were preserved alongside the in-memory excludeCurrentDay=true
        HeatingFinetuneStore reloaded = new HeatingFinetuneStore(stateFile, historyFile, true);
        reloaded.loadFromDisk();
        assertEquals(1, reloaded.historySnapshot().size());
        assertEquals("2026-12-25", reloaded.historySnapshot().get(0).date());
        assertEquals(1.25, reloaded.valloxOffsetC(), 1e-4);
        assertEquals(7, reloaded.valloxOffsetSamples());
        assertEquals("2026-12-26", reloaded.lastCycleDate());
        assertNotNull(reloaded.activeDay());
        assertEquals("2026-12-26", reloaded.activeDay().date());
        assertTrue(reloaded.isExcludeCurrentDay());
    }

    @Test
    void finetuneStoreHealsTornHistoryFileOnLoadFromDiskAndLazyHydration(@TempDir Path dir) throws Exception {
        // 1. Reboot path: loadFromDisk() sees a torn trailing line without '\n'
        Path stateFile = dir.resolve("knx-finetune-state.json");
        Path historyFile = dir.resolve("knx-finetune-history.jsonl");
        HeatingFinetuneModels.DailyRecord day1 = new HeatingFinetuneModels.DailyRecord(
                "2026-12-25", 20.2, 20.9, 20.8, 645, 5.0, 9.0,
                1.0, 0.5, 1.0, 0.5, 78.0, 39.0, 0.4, 640, 20.8, false);
        HeatingFinetuneModels.DailyRecord day2 = new HeatingFinetuneModels.DailyRecord(
                "2026-12-27", 20.3, 21.0, 20.8, 630, 4.8, 8.5,
                1.2, 0.8, 1.2, 0.4, 76.0, 40.0, 0.5, 625, 20.8, false);

        String tornHistory = ee.knx.json.Json.stringify(day1) + "\n{\"date\":\"2026-12-26\",\"tStart";
        java.nio.file.Files.writeString(historyFile, tornHistory, java.nio.charset.StandardCharsets.UTF_8);

        HeatingFinetuneStore store = new HeatingFinetuneStore(stateFile, historyFile, true);
        store.loadFromDisk();
        assertEquals(1, store.historySnapshot().size());
        assertEquals("2026-12-25", store.historySnapshot().get(0).date());

        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("finetune", store);
            // An intervening state-only flush must not clear the pending leading-newline healing flag
            store.setExcludeCurrentDay(true);
            flusher.flushAllDirty();
            assertFalse(store.isDirty());

            // Next history append must prepend '\n' so day2 lands on its own valid JSON line
            store.commitDailyCycle(day2, 0.4, 2, "2026-12-28", null, null);
            flusher.flushAllDirty();
            assertFalse(store.isDirty());
        }

        HeatingFinetuneStore reloaded = new HeatingFinetuneStore(stateFile, historyFile, true);
        reloaded.loadFromDisk();
        assertEquals(2, reloaded.historySnapshot().size());
        assertEquals("2026-12-25", reloaded.historySnapshot().get(0).date());
        assertEquals("2026-12-27", reloaded.historySnapshot().get(1).date());

        // 2. Lazy hydration path: startup loadFromDisk() fails with IO_ERROR, then recovers with a torn history file
        Path lazyStateFile = dir.resolve("lazy-state.json");
        Path lazyHistoryFile = dir.resolve("lazy-history.jsonl");
        java.nio.file.Files.createDirectory(lazyHistoryFile);

        HeatingFinetuneStore lazyStore = new HeatingFinetuneStore(lazyStateFile, lazyHistoryFile, true);
        lazyStore.loadFromDisk();
        lazyStore.commitDailyCycle(day2, 0.4, 2, "2026-12-28", null, null);

        java.nio.file.Files.delete(lazyHistoryFile);
        java.nio.file.Files.writeString(lazyHistoryFile, tornHistory, java.nio.charset.StandardCharsets.UTF_8);

        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("lazy-finetune", lazyStore);
            flusher.flushAllDirty();
            assertFalse(lazyStore.isDirty());
        }

        HeatingFinetuneStore lazyReloaded = new HeatingFinetuneStore(lazyStateFile, lazyHistoryFile, true);
        lazyReloaded.loadFromDisk();
        assertEquals(2, lazyReloaded.historySnapshot().size());
        assertEquals("2026-12-25", lazyReloaded.historySnapshot().get(0).date());
        assertEquals("2026-12-27", lazyReloaded.historySnapshot().get(1).date());
    }

    @Test
    void finetuneStorePreventsDuplicateHistoryOnPartialFlushRebootAndDuplicateLines(@TempDir Path dir)
            throws Exception {
        // 1. Partial flush failure: history APPEND succeeds, state ATOMIC_REPLACE fails -> retry must not duplicate
        Path stateFile = dir.resolve("partial-state.json");
        Path historyFile = dir.resolve("partial-history.jsonl");
        HeatingFinetuneStore store = new HeatingFinetuneStore(stateFile, historyFile, true);
        store.loadFromDisk();

        HeatingFinetuneModels.DailyRecord day1 = new HeatingFinetuneModels.DailyRecord(
                "2026-12-25", 20.2, 20.9, 20.8, 645, 5.0, 9.0,
                1.0, 0.5, 1.0, 0.5, 78.0, 39.0, 0.4, 640, 20.8, false);
        store.commitDailyCycle(day1, 0.5, 1, "2026-12-26", null, null);

        // Make stateFile a non-empty directory so AtomicJsonFile.write(stateFile, ...) fails after history appends
        Files.createDirectory(stateFile);
        Files.writeString(stateFile.resolve("blocker"), "x");

        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("partial", store);
            flusher.flushAllDirty();
            assertTrue(store.isDirty(), "Store must remain dirty because stateFile write failed");
            assertEquals(1, Files.readAllLines(historyFile).size(), "History record should be appended once");

            // Remove directory blocker so next flush succeeds
            Files.delete(stateFile.resolve("blocker"));
            Files.delete(stateFile);
            flusher.flushAllDirty();
            assertFalse(store.isDirty());
        }
        assertEquals(1, Files.readAllLines(historyFile).size(),
                "Retrying failed stateFile write must not append a duplicate history line");

        // 2. Duplicate lines already on disk must be deduplicated by date (latest wins) on loadFromDisk()
        HeatingFinetuneModels.DailyRecord day1Updated = new HeatingFinetuneModels.DailyRecord(
                "2026-12-25", 20.2, 21.3, 20.8, 645, 5.0, 9.0,
                1.0, 0.5, 1.0, 0.5, 78.0, 39.0, 0.4, 640, 20.8, false);
        Files.writeString(historyFile,
                ee.knx.json.Json.stringify(day1) + "\n" + ee.knx.json.Json.stringify(day1Updated) + "\n");
        HeatingFinetuneStore dedupStore = new HeatingFinetuneStore(stateFile, historyFile, true);
        dedupStore.loadFromDisk();
        assertEquals(1, dedupStore.historySnapshot().size(), "Duplicate dates on disk must deduplicate");
        assertEquals(21.3, dedupStore.historySnapshot().get(0).tEndElutuba(), 1e-4,
                "Latest duplicate line for the same date should win");

        // 3. Crash between history append and state replace: reboot at 05:30 must not re-finalize yesterday
        Path crashSettings = dir.resolve("crash-settings.json");
        Path crashState = dir.resolve("crash-state.json");
        Path crashHistory = dir.resolve("crash-history.jsonl");
        SettingsStore settingsStore = new SettingsStore(crashSettings, true);
        settingsStore.saveHeatingFinetune(new SettingsStore.HeatingFinetuneData(true, false, 20.8));

        // Seed stateFile still holding finished activeDay=2026-12-25 (and lastCycleDate=2026-12-25),
        // while historyFile already contains 2026-12-25 from before the crash.
        HeatingFinetuneStore crashSeeder = new HeatingFinetuneStore(crashState, crashHistory, true);
        HeatingFinetuneModels.ActiveDayState finishedYesterday = new HeatingFinetuneModels.ActiveDayState(
                "2026-12-25",
                new HeatingFinetuneModels.MorningReadings(20.2, 22.0, 19.5, 40.0),
                new HeatingFinetuneModels.ValloxOutdoorAccumulator(150.0, 100), // avg 1.5°C vs 0.5°C -> +1.0°C diff
                new HeatingFinetuneModels.ForecastSnapshot(0.5, 78.0, 0.4),
                new HeatingFinetuneModels.DayPlan(640, 20.8, 645, 5.0, 9.0),
                new HeatingFinetuneModels.EveningSnapshot(20.9, 645, 5.0, 9.0));
        crashSeeder.commitDailyCycle(null, 0.5, 3, "2026-12-25", finishedYesterday, null);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("crashSeeder", crashSeeder);
            flusher.flushAllDirty();
        }
        Files.writeString(crashHistory, ee.knx.json.Json.stringify(day1) + "\n");

        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.4);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 21.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP, 19.5);
        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 21.0, 5, 30),
                timer(2, 8, 20.0, 10, 45)
        );
        WeatherClient weather = (date, tz) -> new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(date, 0.5, 75.0, 0.6),
                new WeatherClient.DayWeatherSummary(date.minusDays(1), 0.5, 78.0, 0.4)
        );
        Instant rebootMorning = ZonedDateTime.of(
                LocalDate.of(2026, 12, 26), LocalTime.of(5, 30), TALLINN).toInstant();
        HeatingFinetuneStore crashStore = new HeatingFinetuneStore(crashState, crashHistory, true);
        HeatingFinetuneService svc = new HeatingFinetuneService(
                settingsStore, crashStore, weather, states,
                () -> valloxData(1.0, 40), () -> timers, () -> {},
                Clock.fixed(rebootMorning, ZoneOffset.UTC), TALLINN);
        svc.loadFromStore();
        svc.onMinuteSample(rebootMorning, false);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("crashStore", crashStore);
            flusher.flushAllDirty();
        }

        assertEquals(1, Files.readAllLines(crashHistory).size(),
                "Reboot after crash between append and state replace must not append duplicate history line");
        assertEquals(1, svc.status().trainedDays(), "Model must train on yesterday exactly once");
        assertEquals(3, svc.status().valloxOffsetSamples(),
                "Vallox EWMA offset sample count must not be double-applied for an already-finalized day");
    }

    @Test
    void applySettingsSerializesConcurrentUpdatesArmsAgainstNewTargetAndLeavesStoreCleanOnDiskError(@TempDir Path dir)
            throws Exception {
        Path settingsFile = dir.resolve("settings.json");
        SettingsStore settingsStore = new SettingsStore(settingsFile, true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);

        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 22.0, 5, 30),
                timer(2, 8, 20.0, 15, 0)
        );
        LocalDate d1 = LocalDate.of(2026, 12, 26);
        AtomicReference<Instant> clockNow = new AtomicReference<>(
                ZonedDateTime.of(d1, LocalTime.of(5, 30), TALLINN).toInstant());
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return TALLINN; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return clockNow.get(); }
        };
        WeatherClient.WeatherBundle weather = new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 2.0, 75.0, 0.5),
                new WeatherClient.DayWeatherSummary(d1, 2.0, 75.0, 0.5));

        java.util.concurrent.CountDownLatch knxWriteEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseKnxWrite = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean blockNextWrite = new AtomicBoolean(false);

        try (HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weather,
                states, () -> valloxData(2.0, 40), () -> timers,
                (room, home) -> {
                    if (blockNextWrite.compareAndSet(true, false)) {
                        knxWriteEntered.countDown();
                        try {
                            assertTrue(releaseKnxWrite.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    setGa(states, GroupAddressRegistry.roomHomeGa(room), home);
                },
                () -> {}, mutableClock, TALLINN)) {
            service.loadFromStore();
            service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(false));
            service.onMinuteSample(clockNow.get(), false);
            try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
                flusher.register("finetune", finetuneStore);
                flusher.flushAllDirty();
            }

            Integer oldCutoffMin = service.status().predictedEndMin();
            assertNotNull(oldCutoffMin);
            assertTrue(oldCutoffMin > 5 * 60 + 30 && oldCutoffMin < 14 * 60);

            // 1. Combined { controlMode: true, targetTempC: 22.0 } after oldCutoffMin has passed
            //    must arm against the NEW (later) target rather than immediately triggering Away.
            int afterOldCutoff = oldCutoffMin + 15;
            clockNow.set(ZonedDateTime.of(
                    d1, LocalTime.of(afterOldCutoff / 60, afterOldCutoff % 60), TALLINN).toInstant());
            service.applySettings(new HeatingFinetuneService.SettingsPatch(null, true, 22.0, null));
            assertTrue(service.isControlMode());
            assertEquals(22.0, service.targetTempC(), 1e-4);
            assertNotNull(service.status().controlCutoffMin());
            assertTrue(service.status().controlCutoffMin() > afterOldCutoff,
                    "Raised target should produce a future cutoff: " + service.status().controlCutoffMin());
            assertFalse(service.status().controlCutoffTriggered(),
                    "Combined patch must arm against the new future cutoff without triggering Away");
            assertEquals(Boolean.TRUE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));

            // 2. Settings persistence failure during Control -> Observe must leave store & controlMode clean
            try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
                flusher.register("finetune", finetuneStore);
                flusher.flushAllDirty();
            }
            assertFalse(finetuneStore.isDirty());
            Integer armedCutoff = finetuneStore.activeDay().control().cutoffMin();
            assertNotNull(armedCutoff);

            // Replace settingsFile with a non-empty directory so saveHeatingFinetune throws UncheckedIOException
            byte[] savedSettings = Files.readAllBytes(settingsFile);
            Files.delete(settingsFile);
            Files.createDirectory(settingsFile);
            Files.writeString(settingsFile.resolve("blocker"), "x");

            assertThrows(java.io.UncheckedIOException.class,
                    () -> service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(false)));
            assertTrue(service.isControlMode(), "controlMode must stay unchanged after settings write failure");
            assertEquals(armedCutoff, finetuneStore.activeDay().control().cutoffMin(),
                    "Store control state must not be mutated when settings persistence fails");
            assertFalse(finetuneStore.isDirty(), "Store must not be dirtied when settings persistence fails");

            Files.delete(settingsFile.resolve("blocker"));
            Files.delete(settingsFile);
            Files.write(settingsFile, savedSettings);

            // 3. Serialize concurrent applySettings(controlMode=false) and setEnabled(false) (Vacation Mode):
            //    block applySettings inside its KNX write while setEnabled(false) runs concurrently;
            //    setEnabled(false) must wait and apply cleanly afterwards so Finetune stays disabled.
            setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, false);
            blockNextWrite.set(true);
            AtomicReference<Throwable> disarmErr = new AtomicReference<>();
            Thread disarmThread = new Thread(() -> {
                try {
                    service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(false));
                } catch (Throwable t) {
                    disarmErr.set(t);
                }
            });
            disarmThread.start();
            assertTrue(knxWriteEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));

            AtomicBoolean vacationDone = new AtomicBoolean(false);
            Thread vacationThread = new Thread(() -> {
                service.setEnabled(false);
                vacationDone.set(true);
            });
            vacationThread.start();
            Thread.sleep(40);
            assertFalse(vacationDone.get(), "setEnabled(false) must serialize behind in-flight applySettings()");

            releaseKnxWrite.countDown();
            disarmThread.join(5000);
            vacationThread.join(5000);
            assertNull(disarmErr.get());
            assertTrue(vacationDone.get());
            assertFalse(service.isEnabled(), "Finetune must remain disabled after serialized Vacation Mode disable");
            assertFalse(service.isControlMode(), "Disarm update must not be lost");
            SettingsStore.HeatingFinetuneData persisted = new SettingsStore(settingsFile, true).loadHeatingFinetune();
            assertFalse(persisted.enabled(), "Persisted settings must keep enabled=false");
            assertFalse(persisted.controlMode(), "Persisted settings must keep controlMode=false");
        }
    }

    @Test
    void lazyHydrationDoesNotResurrectClearedStateAndRefitsModelWhenHistoryLoads(@TempDir Path dir)
            throws Exception {
        HeatingFinetuneModels.DailyRecord histRec = new HeatingFinetuneModels.DailyRecord(
                "2026-12-25", 20.2, 20.9, 20.8, 645, 5.0, 9.0,
                1.0, 0.5, 1.0, 0.5, 78.0, 39.0, 0.4, 640, 20.8, false);
        HeatingFinetuneModels.ActiveDayState diskActive = new HeatingFinetuneModels.ActiveDayState(
                "2026-12-26",
                new HeatingFinetuneModels.MorningReadings(20.4, 22.0, 19.5, 40.0),
                new HeatingFinetuneModels.ValloxOutdoorAccumulator(8.0, 4),
                new HeatingFinetuneModels.ForecastSnapshot(2.0, 75.0, 0.5),
                new HeatingFinetuneModels.DayPlan(615, 20.8, 645, 5.0, 10.0),
                null);
        HeatingFinetuneModels.PredictionState diskPred = new HeatingFinetuneModels.PredictionState(
                "2026-12-26", 615, "10:15", 645, "10:45", -30,
                20.4, 2.0, 3.25, 1.25, 75.0, 40.0, 0.5, 20.8, "2026-12-26T03:30:00Z");

        // Helper seed bytes with history + unfinished activeDay + prediction + excludeCurrentDay=true
        Path seedState = dir.resolve("seed-state.json");
        Path seedHist = dir.resolve("seed-history.jsonl");
        HeatingFinetuneStore seeder = new HeatingFinetuneStore(seedState, seedHist, true);
        seeder.commitDailyCycle(histRec, 1.25, 7, "2026-12-26", diskActive, diskPred);
        seeder.setExcludeCurrentDay(true);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("seeder", seeder);
            flusher.flushAllDirty();
        }
        byte[] savedStateBytes = Files.readAllBytes(seedState);
        byte[] savedHistBytes = Files.readAllBytes(seedHist);

        // 1. Disable while unhydrated -> disk recovers -> unfinished activeDay, prediction & exclude must stay cleared,
        //    while history & offset are preserved and HeatingFinetuneService refits its model.
        Path disableState = dir.resolve("disable-state.json");
        Path disableHist = dir.resolve("disable-history.jsonl");
        Files.createDirectory(disableState);
        Files.write(disableHist, savedHistBytes);

        SettingsStore settingsStore = new SettingsStore(dir.resolve("disable-settings.json"), true);
        settingsStore.saveHeatingFinetune(new SettingsStore.HeatingFinetuneData(true, false, 20.8));
        HeatingFinetuneStore disableStore = new HeatingFinetuneStore(disableState, disableHist, true);
        try (HeatingFinetuneService svc = new HeatingFinetuneService(
                settingsStore, disableStore, (d, z) -> null, Map.of(),
                () -> null, List::of, () -> {}, Clock.systemUTC(), TALLINN)) {
            svc.loadFromStore();
            assertEquals(0, svc.status().trainedDays(), "Initial startup failed with IO_ERROR");

            svc.setEnabled(false);

            Files.delete(disableState);
            Files.write(disableState, savedStateBytes);
            try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
                flusher.register("disable", disableStore);
                flusher.flushAllDirty();
            }

            assertNull(disableStore.activeDay(), "Unfinished disk activeDay must not be resurrected after disable");
            assertNull(disableStore.prediction(), "Stale disk prediction must not be resurrected after disable");
            assertFalse(disableStore.isExcludeCurrentDay(), "Stale disk excludeCurrentDay must not be resurrected");
            assertEquals(1.25, disableStore.valloxOffsetC(), 1e-4);
            assertEquals(7, disableStore.valloxOffsetSamples());
            assertEquals(1, svc.status().trainedDays(),
                    "Lazy hydration of history must refit HeatingFinetuneService model immediately");
        }

        // 2. New daily cycle committed while unhydrated -> old disk excludeCurrentDay=true must not contaminate new day
        Path cycleState = dir.resolve("cycle-state.json");
        Path cycleHist = dir.resolve("cycle-history.jsonl");
        Files.createDirectory(cycleState);
        Files.write(cycleHist, savedHistBytes);

        HeatingFinetuneStore cycleStore = new HeatingFinetuneStore(cycleState, cycleHist, true);
        cycleStore.loadFromDisk();
        HeatingFinetuneModels.ActiveDayState newDayActive = new HeatingFinetuneModels.ActiveDayState(
                "2026-12-27",
                new HeatingFinetuneModels.MorningReadings(20.1, 22.0, 19.5, 40.0),
                HeatingFinetuneModels.ValloxOutdoorAccumulator.EMPTY,
                new HeatingFinetuneModels.ForecastSnapshot(1.0, 80.0, 0.3),
                new HeatingFinetuneModels.DayPlan(630, 20.8, 645, 5.0, 10.0),
                null);
        cycleStore.commitDailyCycle(null, null, null, "2026-12-27", newDayActive, null);

        Files.delete(cycleState);
        Files.write(cycleState, savedStateBytes);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("cycle", cycleStore);
            flusher.flushAllDirty();
        }
        assertFalse(cycleStore.isExcludeCurrentDay(),
                "Disk excludeCurrentDay=true from earlier day must not override fresh cycle commit");
        assertEquals("2026-12-27", cycleStore.lastCycleDate());
        assertNotNull(cycleStore.activeDay());
        assertEquals("2026-12-27", cycleStore.activeDay().date());
        assertNull(cycleStore.prediction());
        assertEquals(1, cycleStore.historySnapshot().size());

        // 3. Explicit un-exclude while unhydrated -> disk excludeCurrentDay=true must not be resurrected
        Path unexcludeState = dir.resolve("unexclude-state.json");
        Path unexcludeHist = dir.resolve("unexclude-history.jsonl");
        Files.createDirectory(unexcludeState);
        Files.write(unexcludeHist, savedHistBytes);

        HeatingFinetuneStore unexcludeStore = new HeatingFinetuneStore(unexcludeState, unexcludeHist, true);
        unexcludeStore.loadFromDisk();
        unexcludeStore.setExcludeCurrentDay(false);

        Files.delete(unexcludeState);
        Files.write(unexcludeState, savedStateBytes);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("unexclude", unexcludeStore);
            flusher.flushAllDirty();
        }
        assertFalse(unexcludeStore.isExcludeCurrentDay(),
                "Explicit setExcludeCurrentDay(false) before hydration must not be overwritten by disk true");
        assertNotNull(unexcludeStore.activeDay());
        assertEquals("2026-12-26", unexcludeStore.activeDay().date());
    }

    @Test
    void controlToObserveSwitchDuringDailyCycleDoesNotLeaveStaleCutoffOnCommittedActiveDay(@TempDir Path dir)
            throws Exception {
        SettingsStore settingsStore = new SettingsStore(dir.resolve("settings.json"), true);
        HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                dir.resolve("state.json"), dir.resolve("history.jsonl"), true);

        Map<String, GaValueState> states = new HashMap<>();
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 20.4);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 20.5);
        setGa(states, GroupAddressRegistry.GA_ELUTUBA_HOME, false);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 22.0);
        setGa(states, GroupAddressRegistry.GA_VANNITUBA_HOME, true);
        setGa(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME, false);

        List<BaosRestClient.BaosTimer> timers = List.of(
                timer(1, 8, 22.0, 5, 30),
                timer(2, 8, 20.0, 15, 0)
        );
        LocalDate d1 = LocalDate.of(2026, 12, 26);
        Instant cycleInstant = ZonedDateTime.of(d1, LocalTime.of(5, 29), TALLINN).toInstant();
        WeatherClient.WeatherBundle weather = new WeatherClient.WeatherBundle(
                new WeatherClient.DayWeatherSummary(d1.minusDays(1), 2.0, 75.0, 0.5),
                new WeatherClient.DayWeatherSummary(d1, 2.0, 75.0, 0.5));

        java.util.concurrent.CountDownLatch knxWriteEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseKnxWrite = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean blockFirstCycleWrite = new AtomicBoolean(true);

        try (HeatingFinetuneService service = new HeatingFinetuneService(
                settingsStore, finetuneStore, (today, z) -> weather,
                states, () -> valloxData(2.0, 40), () -> timers,
                (room, home) -> {
                    if (blockFirstCycleWrite.compareAndSet(true, false)) {
                        knxWriteEntered.countDown();
                        try {
                            assertTrue(releaseKnxWrite.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    setGa(states, GroupAddressRegistry.roomHomeGa(room), home);
                },
                () -> {}, Clock.fixed(cycleInstant, ZoneOffset.UTC), TALLINN)) {
            service.loadFromStore();
            service.applySettings(HeatingFinetuneService.SettingsPatch.enableWithControlMode(true));

            // Kick off async 05:29 cycle; it pauses inside Control mode's morning Home write
            service.onMinuteSample(cycleInstant, true);
            assertTrue(knxWriteEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));

            // Concurrently switch Control -> Observe while runDailyCycle holds controlLock;
            // disarm must wait until runDailyCycle finishes committing nextActive, then clear cutoffMin.
            AtomicReference<Throwable> disarmErr = new AtomicReference<>();
            AtomicBoolean disarmDone = new AtomicBoolean(false);
            Thread disarmThread = new Thread(() -> {
                try {
                    service.applySettings(HeatingFinetuneService.SettingsPatch.controlMode(false));
                    disarmDone.set(true);
                } catch (Throwable t) {
                    disarmErr.set(t);
                }
            });
            disarmThread.start();
            Thread.sleep(40);
            assertFalse(disarmDone.get(), "Disarm must wait for runDailyCycle to finish committing under controlLock");

            releaseKnxWrite.countDown();
            disarmThread.join(5000);
            assertNull(disarmErr.get());
            assertTrue(disarmDone.get());

            assertFalse(service.isControlMode());
            assertNotNull(finetuneStore.activeDay());
            assertEquals("2026-12-26", finetuneStore.activeDay().date());
            assertNull(finetuneStore.activeDay().control().cutoffMin(),
                    "Active day committed before Observe switch must have pending cutoffMin cleared");
            assertEquals(Boolean.TRUE, GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME));
        }
    }

    private static void setGa(Map<String, GaValueState> states, String ga, Object val) {
        GaValueState st = states.computeIfAbsent(ga, k -> new GaValueState());
        st.update(val, "test", "test");
    }

    private static BaosRestClient.BaosTimer timer(int id, int dpId, double temp, int hour, int minute) {
        return new BaosRestClient.BaosTimer(
                id, "T" + id, true, "cron", "", WeeklySchedule.ORDERED_DAYS,
                new BaosRestClient.CronTime(hour, minute, 0), null, new BaosRestClient.TimerTarget(dpId, temp));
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
