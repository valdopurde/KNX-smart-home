package ee.knx.service.finetune;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.timer.WeeklySchedule;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ScheduleAreaCalculatorTest {

    // DP 8 = Elutuba Setpoint (5/2/2), DP 5 = Vannituba Setpoint (5/1/7), DP 9 = Magamistuba Setpoint (5/3/2)
    private static List<BaosRestClient.BaosTimer> elutubaGradualRampTimers() {
        return List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 10, 45),
                timer(6, 5, 24.0, 6, 0),
                timer(7, 5, 22.0, 22, 0),
                timer(8, 9, 21.0, 7, 0)
        );
    }

    @Test
    void detectsGradualStartCutoffAndComputesPiecewiseAreaAndExactInversion() {
        List<BaosRestClient.BaosTimer> timers = elutubaGradualRampTimers();
        ScheduleAreaCalculator.ElutubaSchedule sched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, DayOfWeek.MONDAY, 20.0);

        assertTrue(sched.hasCutoffTimer());
        assertEquals(10 * 60 + 45, sched.currentEndMin());
        assertEquals(21.0, sched.extensionSetpointC(), 0.001);
        assertEquals(20.0, sched.setbackSetpointC(), 0.001);

        // At startTemp = 20.2°C:
        // 05:30–06:30 (60m = 1.0h) * (20.5 - 20.2 = 0.3) = 0.300
        // 06:30–08:25 (115m)       * (21.0 - 20.2 = 0.8) = 1.5333...
        // 08:25–09:20 (55m)        * (21.5 - 20.2 = 1.3) = 1.1916...
        // 09:20–10:45 (85m)        * (21.0 - 20.2 = 0.8) = 1.1333...
        // Total = 4.158333... °C·h
        double expectedArea = (60.0 / 60.0) * 0.3
                + (115.0 / 60.0) * 0.8
                + (55.0 / 60.0) * 1.3
                + (85.0 / 60.0) * 0.8;
        double actualArea = sched.scheduledArea(20.2);
        assertEquals(expectedArea, actualArea, 0.001);

        // Inverting the exact current area returns 10:45
        assertEquals(10 * 60 + 45, sched.solveEndMinute(actualArea, 20.2));

        // Requiring 0.8 °C·h MORE extends the final 21.0°C step by 1 hour -> 11:45
        assertEquals(11 * 60 + 45, sched.solveEndMinute(actualArea + 0.8, 20.2));

        // Requiring 0.4 °C·h LESS shortens the final 21.0°C step by 30 minutes -> 10:15
        assertEquals(10 * 60 + 15, sched.solveEndMinute(actualArea - 0.4, 20.2));

        // Requiring 0 area returns minimum bound (05:30)
        assertEquals(ScheduleAreaCalculator.MIN_PREDICTED_END_MIN, sched.solveEndMinute(0.0, 20.2));

        // Requiring extreme area clamps cleanly at 15:00
        assertEquals(ScheduleAreaCalculator.MAX_PREDICTED_END_MIN, sched.solveEndMinute(99.0, 20.2));

        // scheduledAreaUpTo truncates cleanly for Control mode Away cutoffs (e.g. BAOS ends 15:00, Control cut 09:20)
        double expectedUpTo0920 = (60.0 / 60.0) * 0.3
                + (115.0 / 60.0) * 0.8
                + (55.0 / 60.0) * 1.3;
        assertEquals(expectedUpTo0920, sched.scheduledAreaUpTo(20.2, 9 * 60 + 20), 0.001);
        assertEquals(0.0, sched.scheduledAreaUpTo(20.2, 5 * 60 + 30), 0.001);
    }

    @Test
    void otherRoomsAreaIncludesHomeVannitubaAndExcludesAwayMagamistuba() {
        List<BaosRestClient.BaosTimer> timers = elutubaGradualRampTimers();
        Map<String, GaValueState> states = new HashMap<>();
        GaValueState vanHome = new GaValueState();
        vanHome.update(true, "test", "test");
        GaValueState magHome = new GaValueState();
        magHome.update(false, "test", "test");
        states.put(GroupAddressRegistry.GA_VANNITUBA_HOME, vanHome);
        states.put(GroupAddressRegistry.GA_MAGAMISTUBA_HOME, magHome);

        // Vannituba: 05:30–06:00 (0.5h @ 22.0 carry-over) + 06:00–22:00 (16h @ 24.0) + 22:00–23:00 (1h @ 22.0)
        // With Vannituba start temp = 22.0°C: only 16h * (24.0 - 22.0) = 32.0 °C·h
        // Magamistuba is AWAY -> 0.0 °C·h
        double otherArea = ScheduleAreaCalculator.computeOtherRoomsArea(
                timers, DayOfWeek.TUESDAY, states, 22.0, 19.0);
        assertEquals(32.0, otherArea, 0.001);
    }

    @Test
    void roundAndClampMinuteAndSolveEndMinuteNeverOverflowInt() {
        assertEquals(ScheduleAreaCalculator.MAX_PREDICTED_END_MIN,
                ScheduleAreaCalculator.roundAndClampMinute(2.4e9));
        assertEquals(ScheduleAreaCalculator.MAX_PREDICTED_END_MIN,
                ScheduleAreaCalculator.roundAndClampMinute(Double.POSITIVE_INFINITY));
        assertEquals(ScheduleAreaCalculator.MIN_PREDICTED_END_MIN,
                ScheduleAreaCalculator.roundAndClampMinute(-2.4e9));
        assertEquals(ScheduleAreaCalculator.MIN_PREDICTED_END_MIN,
                ScheduleAreaCalculator.roundAndClampMinute(Double.NaN));

        // Tiny extension margin above EPS (1.5e-6) previously overflowed 32-bit int to 05:30 instead of 15:00
        ScheduleAreaCalculator.ElutubaSchedule sched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(elutubaGradualRampTimers(), DayOfWeek.MONDAY, 20.0);
        double nearExtensionStart = sched.extensionSetpointC() - 1.5e-6;
        assertEquals(ScheduleAreaCalculator.MAX_PREDICTED_END_MIN,
                sched.solveEndMinute(60.0, nearExtensionStart),
                "Huge extension minute must clamp to 15:00 rather than overflowing to 05:30");
    }

    @Test
    void wildcardDayOfWeekTimersMatchEveryDay() {
        List<BaosRestClient.BaosTimer> wildcardTimers = List.of(
                new BaosRestClient.BaosTimer(1, "Start", true, "cron", "", List.of("*"),
                        new BaosRestClient.CronTime(5, 30, 0), null, new BaosRestClient.TimerTarget(8, 21.5)),
                new BaosRestClient.BaosTimer(2, "End", true, "cron", "", List.of("*"),
                        new BaosRestClient.CronTime(10, 45, 0), null, new BaosRestClient.TimerTarget(8, 20.0))
        );
        ScheduleAreaCalculator.ElutubaSchedule sched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(wildcardTimers, DayOfWeek.WEDNESDAY, 20.0);
        assertTrue(sched.hasCutoffTimer());
        assertEquals(10 * 60 + 45, sched.currentEndMin());
        assertEquals(21.5, sched.extensionSetpointC(), 0.001);
        assertEquals(20.0, sched.setbackSetpointC(), 0.001);
    }

    @Test
    void detectsDaytimeCutoffEvenWhenDeeperNightSetbackExists() {
        List<BaosRestClient.BaosTimer> multiStage = List.of(
                timer(1, 8, 20.5, 5, 30),
                timer(2, 8, 21.0, 6, 30),
                timer(3, 8, 21.5, 8, 25),
                timer(4, 8, 21.0, 9, 20),
                timer(5, 8, 20.0, 10, 45),
                timer(6, 8, 19.0, 22, 0)
        );
        ScheduleAreaCalculator.ElutubaSchedule sched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(multiStage, DayOfWeek.MONDAY, 20.0);
        assertTrue(sched.hasCutoffTimer());
        assertEquals(10 * 60 + 45, sched.currentEndMin(),
                "Deeper 22:00 night setback must not mask the 10:45 daytime cutoff");
        assertEquals(21.0, sched.extensionSetpointC(), 0.001);
        assertEquals(20.0, sched.setbackSetpointC(), 0.001);
    }

    private static BaosRestClient.BaosTimer timer(int id, int dpId, double temp, int hour, int minute) {
        return new BaosRestClient.BaosTimer(
                id, "T" + id, true, "cron", "", WeeklySchedule.ORDERED_DAYS,
                new BaosRestClient.CronTime(hour, minute, 0), null, new BaosRestClient.TimerTarget(dpId, temp));
    }
}
