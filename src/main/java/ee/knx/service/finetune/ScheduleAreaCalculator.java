package ee.knx.service.finetune;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.service.timer.WeeklySchedule;
import org.jspecify.annotations.Nullable;

import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Computes piecewise scheduled heating demand ("area" in °C·h over 05:30–23:00) directly from live
 * BAOS weekly timers and inverts Elutuba's multi-step gradual start ramp to predict the heating
 * cutoff time.
 */
final class ScheduleAreaCalculator {

    static final int START_MINUTE = 5 * 60 + 30;       // 05:30
    static final int END_MINUTE = 23 * 60;             // 23:00
    static final int MIN_PREDICTED_END_MIN = 5 * 60 + 30; // 05:30 (effectively skip heating)
    static final int MAX_PREDICTED_END_MIN = 15 * 60;     // 15:00 safety upper bound
    static final int DEFAULT_CUTOFF_MIN = 10 * 60 + 45;   // 10:45 fallback when no cutoff timer found
    static final int ROUNDING_MINUTES = 5;
    private static final double EPS = 1e-6;

    record Segment(int startMin, int endMin, double setpointC) {
        double durationHours() {
            return Math.max(0, endMin - startMin) / 60.0;
        }
    }

    record ElutubaSchedule(
            List<Segment> activeSegments,
            int currentEndMin,
            double extensionSetpointC,
            double setbackSetpointC,
            boolean hasCutoffTimer
    ) {
        double scheduledArea(double startTempC) {
            return scheduledAreaUpTo(startTempC, currentEndMin);
        }

        double scheduledAreaUpTo(double startTempC, int maxEndMin) {
            if (maxEndMin <= START_MINUTE) {
                return 0.0;
            }
            double area = 0.0;
            for (Segment seg : activeSegments) {
                if (seg.startMin() >= maxEndMin) {
                    break;
                }
                int segEnd = Math.min(seg.endMin(), maxEndMin);
                double diff = seg.setpointC() - startTempC;
                if (diff > 0.0 && segEnd > seg.startMin()) {
                    area += ((segEnd - seg.startMin()) / 60.0) * diff;
                }
            }
            return area;
        }

        /**
         * Inverts {@link #scheduledArea(double)} monotonically along Elutuba's gradual-start ramp
         * to find the cutoff minute (rounded to 5 minutes and clamped to [05:30, 15:00]) that yields
         * {@code targetArea} °C·h.
         */
        int solveEndMinute(double targetArea, double startTempC) {
            if (!Double.isFinite(targetArea) || targetArea <= EPS) {
                return MIN_PREDICTED_END_MIN;
            }
            double remaining = targetArea;
            int lastEnd = START_MINUTE;
            for (Segment seg : activeSegments) {
                lastEnd = seg.endMin();
                double diff = seg.setpointC() - startTempC;
                if (diff <= EPS) {
                    continue;
                }
                double segArea = seg.durationHours() * diff;
                if (remaining <= segArea + EPS) {
                    double neededMinutes = (remaining / diff) * 60.0;
                    return roundAndClampMinute(seg.startMin() + neededMinutes);
                }
                remaining -= segArea;
            }
            // Need more area than currentEndMin delivers: extend the final active step past currentEndMin.
            double extDiff = extensionSetpointC - startTempC;
            if (extDiff <= EPS) {
                return MAX_PREDICTED_END_MIN;
            }
            double extraMinutes = (remaining / extDiff) * 60.0;
            return roundAndClampMinute(Math.max(lastEnd, currentEndMin) + extraMinutes);
        }
    }

    private record TimerPoint(int minuteOfDay, int secondOfMinute, double setpointC) {}

    private ScheduleAreaCalculator() {}

    static ElutubaSchedule analyzeElutubaSchedule(
            List<BaosRestClient.BaosTimer> timers,
            DayOfWeek dayOfWeek,
            @Nullable Double fallbackSetpointC
    ) {
        List<Segment> window = buildWindowSegments(timers, RoomId.ELUTUBA, dayOfWeek, fallbackSetpointC);
        if (window.isEmpty()) {
            double sp = fallbackSetpointC != null ? fallbackSetpointC : 21.0;
            List<Segment> fallback = List.of(new Segment(START_MINUTE, DEFAULT_CUTOFF_MIN, sp));
            return new ElutubaSchedule(fallback, DEFAULT_CUTOFF_MIN, sp, sp, false);
        }

        // Detect the daytime heating cutoff (e.g. 10:45 -> 20.0°C) within [05:30, 15:00] first so
        // a deeper evening/night setback (e.g. 22:00 -> 19.0°C) does not mask the daytime cutoff.
        int cutoffIdx = findCutoffIndex(window, MAX_PREDICTED_END_MIN);
        if (cutoffIdx < 0) {
            cutoffIdx = findCutoffIndex(window, END_MINUTE);
        }

        if (cutoffIdx < 0) {
            double minSp = Double.POSITIVE_INFINITY;
            double maxSp = Double.NEGATIVE_INFINITY;
            for (Segment seg : window) {
                minSp = Math.min(minSp, seg.setpointC());
                maxSp = Math.max(maxSp, seg.setpointC());
            }
            int endMin = Math.min(DEFAULT_CUTOFF_MIN, END_MINUTE);
            List<Segment> active = truncateSegments(window, endMin);
            double extSp = active.isEmpty() ? maxSp : active.get(active.size() - 1).setpointC();
            return new ElutubaSchedule(active, endMin, extSp, minSp, false);
        }

        int cutoffMin = window.get(cutoffIdx).startMin();
        List<Segment> active = List.copyOf(window.subList(0, cutoffIdx));
        double extSp = window.get(cutoffIdx - 1).setpointC();
        double setbackSp = window.get(cutoffIdx).setpointC();
        return new ElutubaSchedule(active, cutoffMin, extSp, setbackSp, true);
    }

    /**
     * Computes scheduled heating demand (°C·h over 05:30–23:00) for a room using its BAOS timers
     * relative to {@code startTempC}. Returns 0.0 if the room is in AWAY mode.
     */
    static double computeRoomScheduledArea(
            List<BaosRestClient.BaosTimer> timers,
            RoomId room,
            DayOfWeek dayOfWeek,
            @Nullable Boolean roomHome,
            @Nullable Double startTempC,
            @Nullable Double fallbackSetpointC
    ) {
        if (Boolean.FALSE.equals(roomHome) || startTempC == null || !Double.isFinite(startTempC)) {
            return 0.0;
        }
        List<Segment> window = buildWindowSegments(timers, room, dayOfWeek, fallbackSetpointC);
        double area = 0.0;
        for (Segment seg : window) {
            double diff = seg.setpointC() - startTempC;
            if (diff > 0.0) {
                area += seg.durationHours() * diff;
            }
        }
        return area;
    }

    static double computeOtherRoomsArea(
            List<BaosRestClient.BaosTimer> timers,
            DayOfWeek dayOfWeek,
            Map<String, GaValueState> states,
            @Nullable Double vannitubaStartC,
            @Nullable Double magamistubaStartC
    ) {
        double total = 0.0;
        Boolean vanHome = GaValueState.boolVal(states, GroupAddressRegistry.GA_VANNITUBA_HOME);
        Double vanSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_SETPOINT);
        total += computeRoomScheduledArea(timers, RoomId.VANNITUBA, dayOfWeek, vanHome, vannitubaStartC, vanSp);

        Boolean magHome = GaValueState.boolVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME);
        Double magSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT);
        total += computeRoomScheduledArea(timers, RoomId.MAGAMISTUBA, dayOfWeek, magHome, magamistubaStartC, magSp);
        return total;
    }

    static List<Segment> buildWindowSegments(
            List<BaosRestClient.BaosTimer> timers,
            RoomId room,
            DayOfWeek dayOfWeek,
            @Nullable Double fallbackSetpointC
    ) {
        List<BaosRestClient.BaosTimer> roomTimers = filterSetpointTimers(timers, room);
        if (roomTimers.isEmpty()) {
            if (fallbackSetpointC == null || !Double.isFinite(fallbackSetpointC)) {
                return List.of();
            }
            return List.of(new Segment(START_MINUTE, END_MINUTE, fallbackSetpointC));
        }

        List<TimerPoint> dayPoints = pointsForDay(roomTimers, dayOfWeek);
        Double initialSp = resolveSetpointAtStart(roomTimers, dayPoints, dayOfWeek, fallbackSetpointC);
        if (initialSp == null || !Double.isFinite(initialSp)) {
            return List.of();
        }

        List<Segment> segments = new ArrayList<>();
        int curStart = START_MINUTE;
        double curSp = initialSp;
        for (TimerPoint pt : dayPoints) {
            if (pt.minuteOfDay() <= START_MINUTE) {
                continue;
            }
            if (pt.minuteOfDay() >= END_MINUTE) {
                break;
            }
            if (pt.minuteOfDay() > curStart) {
                segments.add(new Segment(curStart, pt.minuteOfDay(), curSp));
                curStart = pt.minuteOfDay();
            }
            curSp = pt.setpointC();
        }
        if (curStart < END_MINUTE) {
            segments.add(new Segment(curStart, END_MINUTE, curSp));
        }
        return List.copyOf(segments);
    }

    static String formatMinuteOfDay(int minuteOfDay) {
        int clamped = Math.max(0, Math.min(24 * 60, minuteOfDay));
        int h = clamped / 60;
        int m = clamped % 60;
        return String.format(Locale.ROOT, "%02d:%02d", h, m);
    }

    static int roundAndClampMinute(double rawMinute) {
        if (Double.isNaN(rawMinute)) {
            return MIN_PREDICTED_END_MIN;
        }
        double clamped = Math.max(MIN_PREDICTED_END_MIN, Math.min(MAX_PREDICTED_END_MIN, rawMinute));
        int rounded = (int) Math.round(clamped / ROUNDING_MINUTES) * ROUNDING_MINUTES;
        return Math.max(MIN_PREDICTED_END_MIN, Math.min(MAX_PREDICTED_END_MIN, rounded));
    }

    private static int findCutoffIndex(List<Segment> window, int maxCutoffStartMin) {
        double minSp = Double.POSITIVE_INFINITY;
        double maxSp = Double.NEGATIVE_INFINITY;
        for (Segment seg : window) {
            if (seg.startMin() > maxCutoffStartMin) {
                break;
            }
            minSp = Math.min(minSp, seg.setpointC());
            maxSp = Math.max(maxSp, seg.setpointC());
        }
        if (maxSp - minSp <= 0.05) {
            return -1;
        }
        int cutoffIdx = -1;
        for (int i = 1; i < window.size(); i++) {
            Segment curSeg = window.get(i);
            if (curSeg.startMin() > maxCutoffStartMin) {
                break;
            }
            double prev = window.get(i - 1).setpointC();
            double cur = curSeg.setpointC();
            if (prev > minSp + 0.05 && cur <= minSp + 0.05) {
                cutoffIdx = i;
            }
        }
        return cutoffIdx;
    }

    private static List<Segment> truncateSegments(List<Segment> window, int maxEndMin) {
        List<Segment> out = new ArrayList<>();
        for (Segment seg : window) {
            if (seg.startMin() >= maxEndMin) {
                break;
            }
            out.add(new Segment(seg.startMin(), Math.min(seg.endMin(), maxEndMin), seg.setpointC()));
        }
        return List.copyOf(out);
    }

    private static List<BaosRestClient.BaosTimer> filterSetpointTimers(
            List<BaosRestClient.BaosTimer> timers, RoomId room
    ) {
        if (timers == null || timers.isEmpty()) {
            return List.of();
        }
        List<BaosRestClient.BaosTimer> out = new ArrayList<>();
        for (BaosRestClient.BaosTimer t : timers) {
            if (t == null || !t.enabled() || t.targetDpId() == null || t.hour() == null || t.minute() == null) {
                continue;
            }
            GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(t.targetDpId());
            if (spec == null || spec.room() != room || spec.dpt() != DptType.DPT_9_001) {
                continue;
            }
            if (asDouble(t.targetValue()) == null) {
                continue;
            }
            out.add(t);
        }
        return out;
    }

    private static List<TimerPoint> pointsForDay(List<BaosRestClient.BaosTimer> roomTimers, DayOfWeek dow) {
        String dayKey = WeeklySchedule.toDayKey(dow);
        List<TimerPoint> pts = new ArrayList<>();
        for (BaosRestClient.BaosTimer t : roomTimers) {
            if (!runsOnDay(t, dayKey)) {
                continue;
            }
            Double sp = asDouble(t.targetValue());
            Integer h = t.hour();
            Integer m = t.minute();
            if (sp == null || h == null || m == null) {
                continue;
            }
            int min = h * 60 + m;
            int sec = t.second() != null ? t.second() : 0;
            pts.add(new TimerPoint(min, sec, sp));
        }
        pts.sort(Comparator.comparingInt(TimerPoint::minuteOfDay).thenComparingInt(TimerPoint::secondOfMinute));
        return pts;
    }

    private static @Nullable Double resolveSetpointAtStart(
            List<BaosRestClient.BaosTimer> roomTimers,
            List<TimerPoint> todayPoints,
            DayOfWeek dow,
            @Nullable Double fallbackSetpointC
    ) {
        Double sp = null;
        for (TimerPoint pt : todayPoints) {
            if (pt.minuteOfDay() <= START_MINUTE) {
                sp = pt.setpointC();
            } else {
                break;
            }
        }
        if (sp != null) {
            return sp;
        }
        // Walk backwards through prior days to find the carry-over setpoint active at 05:30.
        for (int back = 1; back <= 7; back++) {
            DayOfWeek prevDow = dow.minus(back);
            List<TimerPoint> prevPts = pointsForDay(roomTimers, prevDow);
            if (!prevPts.isEmpty()) {
                return prevPts.get(prevPts.size() - 1).setpointC();
            }
        }
        return fallbackSetpointC;
    }

    private static boolean runsOnDay(BaosRestClient.BaosTimer t, String dayKey) {
        List<String> days = t.daysOfWeek();
        if (days == null || days.isEmpty()) {
            return true;
        }
        for (String d : days) {
            if (d != null) {
                String trimmed = d.trim();
                if ("*".equals(trimmed) || dayKey.equalsIgnoreCase(trimmed)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static @Nullable Double asDouble(@Nullable Object val) {
        if (val instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        if (val instanceof String s) {
            try {
                double d = Double.parseDouble(s.trim());
                return Double.isFinite(d) ? d : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
