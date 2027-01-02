import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  applyRoomTempLogUpdate,
  areaPathFromSegments,
  booleanWindowAtMinute,
  buildCellStateSeries,
  buildCo2Series,
  buildFanPctSeries,
  buildRoomSchedule,
  buildRoomTempSeries,
  buildScheduleDayLogData,
  buildValloxHeatingSeries,
  buildValloxTempSchedule,
  cellBypassWindowAtMinute,
  CO2_PPM_ID,
  co2PpmToY,
  collectHiddenLegendIds,
  computeCo2Domain,
  computeFanPctDomain,
  FAN_PCT_ID,
  fanPctToY,
  fmtMinutes,
  isRoomHiddenByDefault,
  isValloxTargetHiddenByDefault,
  loggedBucketAtMinute,
  loggedCellStateAtMinute,
  loggedCo2AtMinute,
  loggedFanPctAtMinute,
  loggedTempAtMinute,
  polylinePathFromPoints,
  resolveFinetuneControlCutoff,
  resolveLegendHidden,
  resolveScheduleDay,
  shouldRecomputeScheduleForTimeChange,
  splitSegmentsAtMinute,
  stepPathFromSegments,
  updateScheduleDayLogCache,
  valueAtMinute
} from "../../main/ts/schedule/schedule-data.ts";
import { getZonedParts } from "../../main/ts/core/time.ts";

describe("schedule-chart pure scheduling logic", () => {
  it("returns constant line when a room has no active setpoint timers", () => {
    const room = { id: "elutuba", name: "Elutuba", setpoint: 21.5 };
    const timers = [
      { id: 1, enabled: false, roomId: "elutuba", dpt: "9.001", targetValue: 23.0, hour: 7, minute: 0, second: 0, daysOfWeek: ["mon"] },
      { id: 2, enabled: true, roomId: "apartment", dpt: "1.xxx", targetValue: false, hour: 9, minute: 0, second: 0, daysOfWeek: ["mon"] }
    ];

    const sched = buildRoomSchedule(room, timers, "mon", true, 600);
    assert.equal(sched.timerCount, 0);
    assert.deepEqual(sched.effectiveSegments, [
      { start: 0, end: 1440, temp: 21.5, label: "No active timers (constant)", isManual: false }
    ]);
  });

  it("carries over previous day timer across midnight and deduplicates same-minute timers", () => {
    const room = { id: "vannituba", name: "Vannituba", setpoint: 24.0 };
    const timers = [
      // Sunday 22:00 -> 21.0°C carries into Monday 00:00..07:00
      { id: 1, enabled: true, roomId: "vannituba", dpt: "9.001", targetValue: 21.0, hour: 22, minute: 0, second: 10, daysOfWeek: ["sun"], description: "Sunday Night" },
      // Two Monday 07:00 timers; later second (40) wins over earlier second (35)
      { id: 2, enabled: true, roomId: "vannituba", dpt: "9.001", targetValue: 23.0, hour: 7, minute: 0, second: 35, daysOfWeek: ["mon"], description: "Old Morning" },
      { id: 3, enabled: true, roomId: "vannituba", dpt: "9.001", targetValue: 24.0, hour: 7, minute: 0, second: 40, daysOfWeek: ["mon"], description: "Warm Morning" }
    ];

    const sched = buildRoomSchedule(room, timers, "mon", false, 600);
    assert.equal(sched.transitions.length, 1);
    assert.equal(sched.transitions[0].temp, 24.0);
    assert.equal(sched.scheduledSegments.length, 2);
    assert.deepEqual(
      sched.scheduledSegments.map((s) => [s.start, s.end, s.temp]),
      [
        [0, 420, 21.0],
        [420, 1440, 24.0]
      ]
    );
    assert.equal(valueAtMinute(sched.scheduledSegments, 120).temp, 21.0);
    assert.equal(valueAtMinute(sched.scheduledSegments, 420).temp, 24.0);
  });

  it("splits active segment for manual override only on today", () => {
    const room = { id: "magamistuba", name: "Magamistuba", setpoint: 22.5 };
    const timers = [
      { id: 1, enabled: true, roomId: "magamistuba", dpt: "9.001", targetValue: 19.5, hour: 7, minute: 0, second: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], description: "Day Eco" },
      { id: 2, enabled: true, roomId: "magamistuba", dpt: "9.001", targetValue: 20.5, hour: 21, minute: 0, second: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], description: "Evening" }
    ];

    const todaySched = buildRoomSchedule(room, timers, "tue", true, 12 * 60);
    assert.equal(todaySched.effectiveSegments.length, 4);
    assert.deepEqual(
      todaySched.effectiveSegments.map((s) => [s.start, s.end, s.temp, s.isManual]),
      [
        [0, 420, 20.5, false],
        [420, 720, 19.5, false],
        [720, 1260, 22.5, true],
        [1260, 1440, 20.5, false]
      ]
    );
    assert.match(todaySched.effectiveSegments[2].label, /Manual override until 21:00/);

    const futureSched = buildRoomSchedule(room, timers, "wed", false, 12 * 60);
    assert.equal(futureSched.effectiveSegments.length, 3);
    assert.ok(futureSched.effectiveSegments.every((s) => !s.isManual));
  });

  it("formats minutes and generates valid SVG step and area paths", () => {
    assert.equal(fmtMinutes(0), "00:00");
    assert.equal(fmtMinutes(455), "07:35");
    assert.equal(fmtMinutes(1440), "24:00");

    const segs = [
      { start: 0, end: 720, temp: 20 },
      { start: 720, end: 1440, temp: 22 }
    ];
    const xOf = (m) => m / 10;
    const yOf = (t) => 100 - t;
    assert.equal(stepPathFromSegments(segs, xOf, yOf), "M 0.0 80.0 L 72.0 80.0 L 72.0 78.0 L 144.0 78.0");
    assert.equal(areaPathFromSegments(segs, xOf, yOf, 120), "M 0.0 80.0 L 72.0 80.0 L 72.0 78.0 L 144.0 78.0 L 144.0 120.0 L 0.0 120.0 Z");
  });

  it("builds logged Vallox Cell bypass windows and resolves Bypass vs Heat Recovery at any hovered minute", () => {
    const sun1800 = new Date(2026, 10, 29, 18, 0, 0);
    const nowMs = sun1800.getTime();
    const sec = (y, m, d, hh, mm) => Math.floor(new Date(y, m, d, hh, mm, 0).getTime() / 1000);

    const log = [
      // Legacy sample without cellBypass -> ignored for cell state
      { ts: sec(2026, 10, 29, 9, 0), vannituba: 24.0 },
      // Heat recovery at 10:00
      { ts: sec(2026, 10, 29, 10, 0), vannituba: 24.1, cellBypass: false },
      // Contiguous bypass run 1: 10:10, 10:20, 10:30 -> window 10:10..10:40 (30 min)
      { ts: sec(2026, 10, 29, 10, 10), vannituba: 24.2, cellBypass: true },
      { ts: sec(2026, 10, 29, 10, 20), vannituba: 24.2, cellBypass: true },
      { ts: sec(2026, 10, 29, 10, 30), vannituba: 24.1, cellBypass: true },
      // Returns to Heat Recovery at 10:40 -> splits next bypass window
      { ts: sec(2026, 10, 29, 10, 40), vannituba: 24.0, cellBypass: false },
      // Separate bypass run 2: 10:50 -> window 10:50..11:00 (10 min)
      { ts: sec(2026, 10, 29, 10, 50), vannituba: 24.0, cellBypass: true },
      // Outage gap (> 20m) before bypass run 3 at 14:00 -> separate window 14:00..14:10
      { ts: sec(2026, 10, 29, 14, 0), vannituba: 24.5, cellBypass: true },
      // Yesterday (Saturday) bypass -> excluded from Sunday
      { ts: sec(2026, 10, 28, 12, 0), vannituba: 24.0, cellBypass: true }
    ];

    const sunCell = buildCellStateSeries(log, "sun", nowMs);
    assert.equal(sunCell.points.length, 7);
    assert.equal(sunCell.bypassWindows.length, 3);
    assert.deepEqual(
      sunCell.bypassWindows.map((w) => [w.start, w.end, w.durationMinutes, w.fullRangeLabel]),
      [
        [10 * 60 + 10, 10 * 60 + 40, 30, "10:10–10:40"],
        [10 * 60 + 50, 11 * 60, 10, "10:50–11:00"],
        [14 * 60, 14 * 60 + 10, 10, "14:00–14:10"]
      ]
    );

    // Hovering inside 10:00..10:09 -> Heat Recovery
    assert.equal(loggedCellStateAtMinute(sunCell.points, 10 * 60 + 5).bypass, false);
    assert.equal(cellBypassWindowAtMinute(sunCell.bypassWindows, 10 * 60 + 5), null);

    // Hovering at 10:38 (inside 10:30..10:40 bypass bucket, closer to 10:40 false) must still report Bypass!
    assert.equal(loggedCellStateAtMinute(sunCell.points, 10 * 60 + 38).bypass, true);
    assert.equal(cellBypassWindowAtMinute(sunCell.bypassWindows, 10 * 60 + 38).durationMinutes, 30);

    // Hovering at 10:40 -> Heat Recovery
    assert.equal(loggedCellStateAtMinute(sunCell.points, 10 * 60 + 40).bypass, false);
    assert.equal(cellBypassWindowAtMinute(sunCell.bypassWindows, 10 * 60 + 40), null);

    // Hovering in mid-gap (12:30) -> null
    assert.equal(loggedCellStateAtMinute(sunCell.points, 12 * 60 + 30), null);

    const satCell = buildCellStateSeries(log, "sat", nowMs);
    assert.equal(satCell.bypassWindows.length, 1);
    assert.equal(satCell.bypassWindows[0].fullRangeLabel, "12:00–12:10");
  });

  it("builds logged Vallox Heating 10-minute windows and resolves active vs idle buckets", () => {
    const sun1800 = new Date(2026, 10, 29, 18, 0, 0);
    const nowMs = sun1800.getTime();
    const sec = (y, m, d, hh, mm) => Math.floor(new Date(y, m, d, hh, mm, 0).getTime() / 1000);

    const log = [
      { ts: sec(2026, 10, 29, 5, 0), vannituba: 24.0, valloxHeating: false },
      { ts: sec(2026, 10, 29, 5, 10), vannituba: 24.0, valloxHeating: true },
      { ts: sec(2026, 10, 29, 5, 20), vannituba: 24.0, valloxHeating: true },
      { ts: sec(2026, 10, 29, 5, 30), vannituba: 24.0, valloxHeating: false },
      { ts: sec(2026, 10, 29, 6, 0), vannituba: 24.1, valloxHeating: true }
    ];

    const heating = buildValloxHeatingSeries(log, "sun", nowMs);
    assert.equal(heating.points.length, 5);
    assert.deepEqual(
      heating.heatingWindows.map((w) => [w.start, w.end, w.durationMinutes, w.fullRangeLabel]),
      [
        [5 * 60 + 10, 5 * 60 + 30, 20, "05:10–05:30"],
        [6 * 60, 6 * 60 + 10, 10, "06:00–06:10"]
      ]
    );
    assert.equal(loggedBucketAtMinute(heating.points, 5 * 60 + 28).heating, true);
    assert.equal(booleanWindowAtMinute(heating.heatingWindows, 5 * 60 + 28).durationMinutes, 20);
    assert.equal(loggedBucketAtMinute(heating.points, 5 * 60 + 32).heating, false);
    assert.equal(booleanWindowAtMinute(heating.heatingWindows, 5 * 60 + 32), null);
  });

  it("builds Vallox Target temperature schedule with constant fallback and timer transitions", () => {
    const constant = buildValloxTempSchedule({ homeTargetTempC: 18.0 }, [], "mon", false, 600);
    assert.equal(constant.timerCount, 0);
    assert.equal(constant.room.name, "Vallox Target");
    assert.deepEqual(constant.effectiveSegments, [
      { start: 0, end: 1440, temp: 18.0, label: "No active timers (constant)", isManual: false }
    ]);

    const timers = [
      { id: 1, enabled: true, description: "Vallox Day", targetTempC: 18.0, hour: 7, minute: 0, daysOfWeek: ["mon", "sun"] },
      { id: 2, enabled: true, description: "Vallox Night", targetTempC: 16.0, hour: 22, minute: 0, daysOfWeek: ["mon", "sun"] }
    ];
    const sched = buildValloxTempSchedule({ homeTargetTempC: 18.0 }, timers, "mon", false, 600);
    assert.equal(sched.timerCount, 2);
    assert.deepEqual(
      sched.scheduledSegments.map((s) => [s.start, s.end, s.temp]),
      [
        [0, 420, 16.0],
        [420, 1320, 18.0],
        [1320, 1440, 16.0]
      ]
    );
  });

  it("builds 7-day room temperature series by day, excludes 7d-ago afternoon from today, splits gaps > 20m, and looks up hover points", () => {
    // Local Sunday 2026-11-29 10:30:00
    const sun1030 = new Date(2026, 10, 29, 10, 30, 0);
    const nowMs = sun1030.getTime();
    const sec = (y, m, d, hh, mm) => Math.floor(new Date(y, m, d, hh, mm, 0).getTime() / 1000);

    const log = [
      // Older than 7 days (> 168h): Sat Nov 21 22:00 -> excluded
      { ts: sec(2026, 10, 21, 22, 0), vannituba: 23.8, elutuba: 20.8, magamistuba: 19.3 },
      // 7 days ago on the SAME weekday (Sun Nov 22 14:00, 164.5h < 168h ago) -> excluded when viewing Today ("sun")
      { ts: sec(2026, 10, 22, 14, 0), vannituba: 26.4, elutuba: 22.4, magamistuba: 20.8 },
      // 6 days ago (Monday Nov 23 15:00) -> mapped to "mon"
      { ts: sec(2026, 10, 23, 15, 0), vannituba: 24.7, elutuba: 21.4, magamistuba: 19.9 },
      { ts: sec(2026, 10, 23, 15, 10), vannituba: 24.8, elutuba: 21.5, magamistuba: 20.0 },
      // Yesterday (Saturday Nov 28, > 24h ago at 09:00 and evening at 22:00..22:10) -> mapped to "sat"
      { ts: sec(2026, 10, 28, 9, 0), vannituba: 24.0, elutuba: 21.0, magamistuba: 19.5 },
      { ts: sec(2026, 10, 28, 22, 0), vannituba: 25.1, elutuba: 21.6, magamistuba: 20.1 },
      { ts: sec(2026, 10, 28, 22, 10), vannituba: 25.2, elutuba: 21.5, magamistuba: 20.0 },
      // Today (Sunday Nov 29) run 1: 08:00, 08:10
      { ts: sec(2026, 10, 29, 8, 0), vannituba: 25.3, elutuba: 21.8, magamistuba: 20.2 },
      { ts: sec(2026, 10, 29, 8, 10), vannituba: 25.5, elutuba: 21.9, magamistuba: 20.3 },
      // 50-minute outage gap -> Today run 2: 09:00, 09:10
      { ts: sec(2026, 10, 29, 9, 0), vannituba: 25.0, elutuba: 21.7, magamistuba: 20.1 },
      { ts: sec(2026, 10, 29, 9, 10), vannituba: 25.1, elutuba: 21.7, magamistuba: 20.2 }
    ];

    const monBath = buildRoomTempSeries(log, "vannituba", "mon", nowMs);
    assert.equal(monBath.points.length, 2);
    assert.deepEqual(monBath.points.map((p) => [p.min, p.temp]), [
      [15 * 60, 24.7],
      [15 * 60 + 10, 24.8]
    ]);

    const satBath = buildRoomTempSeries(log, "vannituba", "sat", nowMs);
    assert.equal(satBath.points.length, 3);
    assert.equal(satBath.runs.length, 2);
    assert.deepEqual(satBath.points.map((p) => [p.min, p.temp]), [
      [9 * 60, 24.0],
      [22 * 60, 25.1],
      [22 * 60 + 10, 25.2]
    ]);

    const sunBath = buildRoomTempSeries(log, "vannituba", "sun", nowMs);
    assert.equal(sunBath.points.length, 4, "7-days-ago Sunday 14:00 sample must not appear on Today");
    assert.equal(sunBath.runs.length, 2, "50-minute gap must split into 2 contiguous runs");
    assert.equal(sunBath.runs[0].length, 2);
    assert.equal(sunBath.runs[1].length, 2);

    const path = polylinePathFromPoints(sunBath.runs[0], (m) => m, (t) => t);
    assert.equal(path, "M 480.0 25.3 L 490.0 25.5");

    assert.equal(loggedTempAtMinute(sunBath.points, 488).temp, 25.5);
    assert.equal(loggedTempAtMinute(sunBath.points, 515), null, "Mid-outage minute has no logged sample");
    assert.equal(loggedTempAtMinute(sunBath.points, 14 * 60), null, "Future minute on Today has no logged sample");
  });

  it("rolls selected schedule day forward to today after overnight sleep / midnight rollover", () => {
    // Within the same calendar day, user's manually chosen pill (e.g. Saturday on a Monday) is preserved
    assert.deepEqual(resolveScheduleDay("sat", "mon", "mon"), {
      selectedDay: "sat",
      lastTodayKey: "mon",
      rolledOver: false
    });

    // Next morning after sleep (Monday -> Tuesday): rolls selected day forward to Tuesday ("tue")
    assert.deepEqual(resolveScheduleDay("mon", "mon", "tue"), {
      selectedDay: "tue",
      lastTodayKey: "tue",
      rolledOver: true
    });

    // Even if user inspected another day last night, waking on a new calendar day advances to today
    assert.deepEqual(resolveScheduleDay("sat", "mon", "tue"), {
      selectedDay: "tue",
      lastTodayKey: "tue",
      rolledOver: true
    });
  });

  it("keeps repeated local-hour points distinct and avoids backwards slash on DST fall-back", () => {
    // 2026-10-25 in Europe/Tallinn (or any DST fall-back day): find a day where local offset changes,
    // or verify monotonic-ts deduplication when two distinct epochs map to the same calendar day.
    const day = new Date(2026, 9, 25, 12, 0, 0);
    const nowMs = day.getTime();
    const t0 = Math.floor(new Date(2026, 9, 25, 2, 40, 0).getTime() / 1000);
    // Construct 10-minute epoch sequence spanning 02:40 through +2h (covers repeated hour in DST zones,
    // and stays monotonic in non-DST zones).
    const log = [];
    for (let i = 0; i <= 12; i++) {
      log.push({ ts: t0 + i * 600, vannituba: 21.0 + i * 0.1 });
    }
    const series = buildRoomTempSeries(log, "vannituba", "sun", nowMs);
    assert.equal(series.points.length, 13, "Distinct epoch samples must not overwrite each other");
    for (const run of series.runs) {
      for (let i = 1; i < run.length; i++) {
        assert.ok(run[i].min >= run[i - 1].min, "Runs must never step backward in x-axis minutes");
      }
    }
  });

  it("recomputes schedule on time change when manual override is active or a segment boundary is crossed", () => {
    const seg1 = { start: 0, end: 1260, temp: 19.5, label: "Day", isManual: false };
    const seg2 = { start: 1260, end: 1440, temp: 20.5, label: "Evening", isManual: false };
    const steadySeries = [{ scheduledSegments: [seg1, seg2], effectiveSegments: [seg1, seg2] }];
    steadySeries[0].effectiveSegments = steadySeries[0].scheduledSegments;

    assert.equal(shouldRecomputeScheduleForTimeChange(steadySeries, true, 720, 721), false);
    assert.equal(shouldRecomputeScheduleForTimeChange(steadySeries, true, 1259, 1260), true);
    assert.equal(shouldRecomputeScheduleForTimeChange(steadySeries, false, 1259, 1260), false);

    const overrideSeries = [{
      scheduledSegments: [seg1, seg2],
      effectiveSegments: [
        { start: 0, end: 720, temp: 19.5, label: "Day", isManual: false },
        { start: 720, end: 1260, temp: 22.0, label: "Manual", isManual: true },
        seg2
      ]
    }];
    assert.equal(shouldRecomputeScheduleForTimeChange(overrideSeries, true, 720, 721), true);
    assert.equal(shouldRecomputeScheduleForTimeChange(overrideSeries, true, 720, 720), false);
    assert.equal(shouldRecomputeScheduleForTimeChange(overrideSeries, false, 720, 721), false);
  });

  it("extracts all day log series in one pass identically across normal days, DST transitions, and fractional timezones", () => {
    const rooms = ["vannituba", "elutuba", "magamistuba"];
    const scenarios = [
      {
        label: "normal winter day in Europe/Tallinn",
        tz: "Europe/Tallinn",
        nowMs: Date.parse("2026-12-21T16:00:00Z"),
        dayKey: "mon",
        startSec: Math.floor(Date.parse("2026-12-20T21:00:00Z") / 1000),
        count: 160
      },
      {
        label: "DST spring-forward day in Europe/Tallinn (23h)",
        tz: "Europe/Tallinn",
        nowMs: Date.parse("2026-03-29T16:00:00Z"),
        dayKey: "sun",
        startSec: Math.floor(Date.parse("2026-03-28T20:00:00Z") / 1000),
        count: 168
      },
      {
        label: "DST fall-back day in Europe/Tallinn (25h repeated hour)",
        tz: "Europe/Tallinn",
        nowMs: Date.parse("2026-10-25T18:00:00Z"),
        dayKey: "sun",
        startSec: Math.floor(Date.parse("2026-10-24T20:00:00Z") / 1000),
        count: 174
      },
      {
        label: "half-hour offset timezone (Asia/Kolkata UTC+5:30)",
        tz: "Asia/Kolkata",
        nowMs: Date.parse("2026-07-15T14:00:00Z"),
        dayKey: "wed",
        startSec: Math.floor(Date.parse("2026-07-14T17:00:00Z") / 1000),
        count: 168
      }
    ];

    for (const sc of scenarios) {
      const log = [];
      for (let i = 0; i < sc.count; i++) {
        log.push({
          ts: sc.startSec + i * 600,
          vannituba: 22 + (i % 5) * 0.2,
          elutuba: 20.5 + (i % 4) * 0.1,
          magamistuba: 19.5 + (i % 3) * 0.1,
          cellBypass: i % 12 === 0 || i % 12 === 1,
          valloxHeating: i % 18 === 0,
          fanPct: 30 + (i % 40),
          co2Ppm: 450 + (i % 30) * 10
        });
      }
      // Include a sparse same-ts pair and an out-of-order earlier entry to exercise sorting & per-series dedup
      const sampleTs = sc.startSec + 40 * 600;
      log.push({ ts: sampleTs, elutuba: 25.5 });
      log.push({ ts: sc.startSec - 86_400, cellBypass: true });

      const combined = buildScheduleDayLogData(log, rooms, sc.dayKey, sc.nowMs, sc.tz);
      for (const roomId of rooms) {
        assert.deepEqual(
          combined.roomTempSeries.get(roomId),
          buildRoomTempSeries(log, roomId, sc.dayKey, sc.nowMs, sc.tz),
          `${sc.label}: room ${roomId}`
        );
      }
      assert.deepEqual(
        combined.cellSeries,
        buildCellStateSeries(log, sc.dayKey, sc.nowMs, sc.tz),
        `${sc.label}: cellSeries`
      );
      assert.deepEqual(
        combined.valloxHeatingSeries,
        buildValloxHeatingSeries(log, sc.dayKey, sc.nowMs, sc.tz),
        `${sc.label}: valloxHeatingSeries`
      );
      assert.deepEqual(
        combined.fanPctSeries,
        buildFanPctSeries(log, sc.dayKey, sc.nowMs, sc.tz),
        `${sc.label}: fanPctSeries`
      );
      assert.deepEqual(
        combined.co2Series,
        buildCo2Series(log, sc.dayKey, sc.nowMs, sc.tz),
        `${sc.label}: co2Series`
      );
      assert.equal(combined.hasCellLog, true, `${sc.label}: hasCellLog`);
      assert.equal(combined.hasValloxHeatingLog, true, `${sc.label}: hasValloxHeatingLog`);
      assert.equal(combined.hasFanPctLog, true, `${sc.label}: hasFanPctLog`);
      assert.equal(combined.hasCo2Log, true, `${sc.label}: hasCo2Log`);

      // Verify DST fall-back never slashes backward within any contiguous run
      for (const run of combined.roomTempSeries.get("vannituba").runs) {
        for (let i = 1; i < run.length; i++) {
          assert.ok(run[i].min >= run[i - 1].min, `${sc.label}: monotonic run x-axis`);
        }
      }
    }
  });

  it("merges single-bucket and multi-bucket roomTempLog deltas and prunes expired samples", () => {
    const nowSec = 1_765_000_200;
    const nowMs = nowSec * 1000;
    const expiredTs = nowSec - 7 * 24 * 3600 - 1200;
    const b1 = nowSec - 600;
    const b2 = nowSec;

    const initial = [
      { ts: expiredTs, vannituba: 23.0 },
      { ts: b1, vannituba: 24.0, cellBypass: false }
    ];

    // 1. Single-bucket delta appends new bucket and prunes >7d expired bucket
    const afterAppend = applyRoomTempLogUpdate(
      initial,
      { sample: { ts: b2, vannituba: 24.5, cellBypass: false } },
      nowMs
    );
    assert.deepEqual(afterAppend, [
      { ts: b1, vannituba: 24.0, cellBypass: false },
      { ts: b2, vannituba: 24.5, cellBypass: false }
    ]);

    // 2. Single-bucket delta updates latest bucket in place (e.g. cellBypass flipped to true)
    const afterUpdate = applyRoomTempLogUpdate(
      afterAppend,
      { sample: { ts: b2, vannituba: 24.6, cellBypass: true } },
      nowMs
    );
    assert.deepEqual(afterUpdate, [
      { ts: b1, vannituba: 24.0, cellBypass: false },
      { ts: b2, vannituba: 24.6, cellBypass: true }
    ]);

    // 3. Multi-bucket delta inserts out-of-order bucket and appends new bucket cleanly
    const bMid = b1 + 300;
    const b3 = b2 + 600;
    const afterMulti = applyRoomTempLogUpdate(
      afterUpdate,
      { samples: [{ ts: bMid, vannituba: 24.2 }, { ts: b3, vannituba: 24.7 }] },
      nowMs + 600_000
    );
    assert.deepEqual(afterMulti.map((s) => s.ts), [b1, bMid, b2, b3]);

    // 4. Full snapshot payload replaces log verbatim
    const replaced = applyRoomTempLogUpdate(afterMulti, { roomTempLog: [{ ts: b3, vannituba: 25.0 }] }, nowMs);
    assert.deepEqual(replaced, [{ ts: b3, vannituba: 25.0 }]);
  });

  it("hides rooms on Away by default on the temperature graph while respecting manual legend overrides", () => {
    const rooms = [
      { id: "vannituba", name: "Vannituba", home: true },
      { id: "elutuba", name: "Elutuba", home: false },
      { id: "magamistuba", name: "Magamistuba", home: null }
    ];
    const overrides = new Map();

    const activeVxTimers = [{ id: 1, enabled: true, targetTempC: 16.0, hour: 22, minute: 0, daysOfWeek: ["mon"] }];
    const disabledVxTimers = [{ id: 1, enabled: false, targetTempC: 16.0, hour: 22, minute: 0, daysOfWeek: ["mon"] }];

    // Defaults: Home -> visible, Away -> hidden, unknown -> visible, non-room series -> visible
    assert.equal(isRoomHiddenByDefault(rooms[0]), false);
    assert.equal(isRoomHiddenByDefault(rooms[1]), true);
    assert.equal(isRoomHiddenByDefault(rooms[2]), false);
    assert.equal(isValloxTargetHiddenByDefault([]), true);
    assert.equal(isValloxTargetHiddenByDefault(disabledVxTimers), true);
    assert.equal(isValloxTargetHiddenByDefault(activeVxTimers), false);

    assert.equal(resolveLegendHidden("vannituba", rooms, overrides, activeVxTimers), false);
    assert.equal(resolveLegendHidden("elutuba", rooms, overrides, activeVxTimers), true);
    assert.equal(resolveLegendHidden("magamistuba", rooms, overrides, activeVxTimers), false);
    assert.equal(resolveLegendHidden("vallox-target", rooms, overrides, activeVxTimers), false);
    assert.equal(resolveLegendHidden("vallox-target", rooms, overrides, []), true);
    assert.equal(resolveLegendHidden("vallox-target", rooms, overrides, disabledVxTimers), true);
    assert.equal(resolveLegendHidden("actual-temps", rooms, overrides, activeVxTimers), false);
    assert.deepEqual(collectHiddenLegendIds(rooms, overrides, activeVxTimers), ["elutuba"]);
    assert.deepEqual(collectHiddenLegendIds(rooms, overrides, []), ["elutuba", "vallox-target"]);
    assert.deepEqual(collectHiddenLegendIds(rooms, overrides, disabledVxTimers), ["elutuba", "vallox-target"]);

    // Live transition when user has NOT manually toggled a room:
    // magamistuba resolves from null -> false (Away) -> becomes hidden automatically
    const updatedRooms = [
      { id: "vannituba", name: "Vannituba", home: true },
      { id: "elutuba", name: "Elutuba", home: true },
      { id: "magamistuba", name: "Magamistuba", home: false }
    ];
    assert.deepEqual(collectHiddenLegendIds(updatedRooms, overrides, activeVxTimers), ["magamistuba"]);

    // Manual override: user clicks Away room or disabled Vallox Target to show it, and clicks Home room to hide it
    overrides.set("magamistuba", false);
    overrides.set("vannituba", true);
    overrides.set("cooling", true);
    overrides.set("vallox-target", false);
    assert.equal(resolveLegendHidden("magamistuba", updatedRooms, overrides, disabledVxTimers), false);
    assert.equal(resolveLegendHidden("vannituba", updatedRooms, overrides, disabledVxTimers), true);
    assert.equal(resolveLegendHidden("cooling", updatedRooms, overrides, disabledVxTimers), true);
    assert.equal(resolveLegendHidden("vallox-target", updatedRooms, overrides, disabledVxTimers), false);
    assert.equal(resolveLegendHidden(FAN_PCT_ID, updatedRooms, overrides, disabledVxTimers), false);
    assert.equal(resolveLegendHidden(CO2_PPM_ID, updatedRooms, overrides, disabledVxTimers), false);
    assert.deepEqual(collectHiddenLegendIds(updatedRooms, overrides, disabledVxTimers), ["cooling", "vannituba"]);

    // Heating Finetune Control mode: Elutuba stays visible by default even when Away, while Magamistuba stays hidden
    const controlAwayRooms = [
      { id: "vannituba", name: "Vannituba", home: true },
      { id: "elutuba", name: "Elutuba", home: false },
      { id: "magamistuba", name: "Magamistuba", home: false }
    ];
    const emptyOverrides = new Map();
    const controlOn = { enabled: true, controlMode: true };
    const observeOn = { enabled: true, controlMode: false };
    assert.equal(isRoomHiddenByDefault(controlAwayRooms[1], observeOn), true);
    assert.equal(isRoomHiddenByDefault(controlAwayRooms[1], controlOn), false);
    assert.equal(isRoomHiddenByDefault(controlAwayRooms[2], controlOn), true);
    assert.deepEqual(collectHiddenLegendIds(controlAwayRooms, emptyOverrides, activeVxTimers, observeOn),
      ["elutuba", "magamistuba"]);
    assert.deepEqual(collectHiddenLegendIds(controlAwayRooms, emptyOverrides, activeVxTimers, controlOn),
      ["magamistuba"]);
  });

  it("builds 10-minute Fan % series, splits outage gaps, builds % polyline, and resolves hover point", () => {
    const sun1800 = new Date(2026, 11, 6, 18, 0, 0);
    const nowMs = sun1800.getTime();
    const sec = (y, m, d, hh, mm) => Math.floor(new Date(y, m, d, hh, mm, 0).getTime() / 1000);

    const log = [
      // Legacy sample without fanPct -> ignored
      { ts: sec(2026, 11, 6, 7, 0), vannituba: 24.0 },
      // Run 1: 08:00 (48%), 08:10 (68%)
      { ts: sec(2026, 11, 6, 8, 0), vannituba: 24.1, fanPct: 48 },
      { ts: sec(2026, 11, 6, 8, 10), vannituba: 24.2, fanPct: 68 },
      // Out-of-range ignored
      { ts: sec(2026, 11, 6, 8, 20), fanPct: 140 },
      // Gap > 20 min -> Run 2: 09:00 (30%)
      { ts: sec(2026, 11, 6, 9, 0), vannituba: 24.0, fanPct: 30 },
      // Yesterday (Saturday) -> excluded from Sunday
      { ts: sec(2026, 11, 5, 12, 0), fanPct: 15 }
    ];

    const sunFan = buildFanPctSeries(log, "sun", nowMs);
    assert.equal(sunFan.points.length, 3);
    assert.equal(sunFan.runs.length, 2);
    assert.deepEqual(sunFan.points.map((p) => [p.min, p.pct]), [
      [8 * 60, 48],
      [8 * 60 + 10, 68],
      [9 * 60, 30]
    ]);

    const path = polylinePathFromPoints(sunFan.runs[0], (m) => m, (pct) => 100 - pct, "pct");
    assert.equal(path, "M 480.0 52.0 L 490.0 32.0");
    assert.equal(loggedFanPctAtMinute(sunFan.points, 8 * 60 + 8).pct, 68);
    assert.equal(loggedFanPctAtMinute(sunFan.points, 8 * 60 + 35), null);

    const satFan = buildFanPctSeries(log, "sat", nowMs);
    assert.equal(satFan.points.length, 1);
    assert.equal(satFan.points[0].pct, 15);
  });

  it("computes dynamic Fan % Y-axis domain in 10% steps and caps max at 100%", () => {
    // Fan % 48 -> min 30%, max 60%, step 10%
    assert.deepEqual(computeFanPctDomain([{ pct: 48 }]), { pctMin: 30, pctMax: 60, pctStep: 10 });
    // Range 15%..72% -> min 0%, max 90%, step 30%
    assert.deepEqual(computeFanPctDomain([{ pct: 15 }, { pct: 72 }]), { pctMin: 0, pctMax: 90, pctStep: 30 });
    // High value 95% -> capped at 100%
    assert.deepEqual(computeFanPctDomain([{ pct: 48 }, { pct: 95 }]), { pctMin: 30, pctMax: 100, pctStep: 10 });
    // Constant 100% -> 80%..100% (min 20% span, never > 100%)
    assert.deepEqual(computeFanPctDomain([{ pct: 100 }]), { pctMin: 80, pctMax: 100, pctStep: 10 });
    // Constant 0% -> 0%..20% (min 20% span, never < 0%)
    assert.deepEqual(computeFanPctDomain([{ pct: 0 }]), { pctMin: 0, pctMax: 20, pctStep: 10 });
    // Empty -> default 0%..100%
    assert.deepEqual(computeFanPctDomain([]), { pctMin: 0, pctMax: 100, pctStep: 20 });

    // Dynamic fanPctToY mapping for 30%..60%
    assert.equal(fanPctToY(60, 20, 150, 30, 60), 20);
    assert.equal(fanPctToY(30, 20, 150, 30, 60), 170);
    assert.equal(fanPctToY(45, 20, 150, 30, 60), 95);
    assert.equal(fanPctToY(10, 20, 150, 30, 60), 170); // clamps to pctMin
  });

  it("builds 10-minute CO2 series, splits outage gaps, builds ppm polyline, and resolves hover point", () => {
    const fri1800 = new Date(2026, 11, 11, 18, 0, 0);
    const nowMs = fri1800.getTime();
    const sec = (y, m, d, hh, mm) => Math.floor(new Date(y, m, d, hh, mm, 0).getTime() / 1000);

    const log = [
      // Legacy sample without co2Ppm -> ignored
      { ts: sec(2026, 11, 11, 7, 0), vannituba: 24.0 },
      // Run 1: 08:00 (520.4 ppm), 08:10 (680.8 ppm)
      { ts: sec(2026, 11, 11, 8, 0), vannituba: 24.1, co2Ppm: 520.4 },
      { ts: sec(2026, 11, 11, 8, 10), vannituba: 24.2, co2Ppm: 680.8 },
      // Out-of-range values ignored (0 ppm warm-up / >10000 ppm)
      { ts: sec(2026, 11, 11, 8, 20), co2Ppm: 0 },
      { ts: sec(2026, 11, 11, 8, 30), co2Ppm: 15000 },
      // Gap > 20 min -> Run 2: 09:00 (460.2 ppm)
      { ts: sec(2026, 11, 11, 9, 0), vannituba: 24.0, co2Ppm: 460.2 },
      // Yesterday (Thursday) -> excluded from Friday
      { ts: sec(2026, 11, 10, 12, 0), co2Ppm: 890.5 }
    ];

    const friCo2 = buildCo2Series(log, "fri", nowMs);
    assert.equal(friCo2.points.length, 3);
    assert.equal(friCo2.runs.length, 2);
    assert.deepEqual(friCo2.points.map((p) => [p.min, p.ppm]), [
      [8 * 60, 520.4],
      [8 * 60 + 10, 680.8],
      [9 * 60, 460.2]
    ]);

    const path = polylinePathFromPoints(friCo2.runs[0], (m) => m, (ppm) => 1000 - ppm, "ppm");
    assert.equal(path, "M 480.0 479.6 L 490.0 319.2");
    assert.equal(loggedCo2AtMinute(friCo2.points, 8 * 60 + 8).ppm, 680.8);
    assert.equal(loggedCo2AtMinute(friCo2.points, 8 * 60 + 35), null);

    const thuCo2 = buildCo2Series(log, "thu", nowMs);
    assert.equal(thuCo2.points.length, 1);
    assert.equal(thuCo2.points[0].ppm, 890.5);
  });

  it("computes dynamic CO2 Y-axis domain with clean steps and maps ppm to Y coordinates", () => {
    // Empty -> default 400..1000 step 200
    assert.deepEqual(computeCo2Domain([]), { co2Min: 400, co2Max: 1000, co2Step: 200 });
    // Single constant reading 450 ppm -> padded with min 200 span -> 350..550 step 50
    assert.deepEqual(computeCo2Domain([{ ppm: 450 }]), { co2Min: 350, co2Max: 550, co2Step: 50 });
    // Normal day 430..840 ppm -> 300..900 step 100
    assert.deepEqual(computeCo2Domain([{ ppm: 430 }, { ppm: 840 }]), { co2Min: 300, co2Max: 900, co2Step: 100 });
    // Busy evening 450..1180 ppm -> 200..1400 step 200
    assert.deepEqual(computeCo2Domain([{ ppm: 450 }, { ppm: 1180 }]), { co2Min: 200, co2Max: 1400, co2Step: 200 });
    // High spike 450..2100 ppm -> 0..2500 step 500
    assert.deepEqual(computeCo2Domain([{ ppm: 450 }, { ppm: 2100 }]), { co2Min: 0, co2Max: 2500, co2Step: 500 });

    // Dynamic co2PpmToY mapping for 400..1000
    assert.equal(co2PpmToY(1000, 20, 150, 400, 1000), 20);
    assert.equal(co2PpmToY(400, 20, 150, 400, 1000), 170);
    assert.equal(co2PpmToY(700, 20, 150, 400, 1000), 95);
    assert.equal(co2PpmToY(200, 20, 150, 400, 1000), 170); // clamps to co2Min
  });
});

function createChartFakeEl(tagName = "div") {
  const classes = new Set();
  const attrs = new Map();
  const listeners = new Map();
  const children = [];
  let _innerHTML = "";
  const el = {
    tagName: tagName.toUpperCase(),
    dataset: {},
    style: {},
    clientWidth: 820,
    clientHeight: 260,
    classList: {
      add(...cls) { cls.forEach((c) => classes.add(c)); },
      remove(...cls) { cls.forEach((c) => classes.delete(c)); },
      toggle(c, force) {
        if (force === undefined) {
          if (classes.has(c)) { classes.delete(c); return false; }
          classes.add(c); return true;
        }
        if (force) classes.add(c); else classes.delete(c);
        return Boolean(force);
      },
      contains(c) { return classes.has(c); }
    },
    get className() { return [...classes].join(" "); },
    set className(v) {
      classes.clear();
      String(v).split(/\s+/).filter(Boolean).forEach((c) => classes.add(c));
    },
    get children() { return children; },
    get innerHTML() { return _innerHTML; },
    set innerHTML(v) {
      _innerHTML = String(v);
      if (_innerHTML === "") children.length = 0;
    },
    setAttribute(k, v) { attrs.set(k, String(v)); },
    getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
    addEventListener(type, fn) {
      const list = listeners.get(type) || [];
      list.push(fn);
      listeners.set(type, list);
    },
    click() {
      for (const fn of listeners.get("click") || []) fn({ target: el });
    },
    dispatch(type, event) {
      for (const fn of listeners.get(type) || []) fn(event);
    },
    appendChild(child) {
      children.push(child);
      return child;
    },
    querySelector() { return null; },
    querySelectorAll() { return []; },
    contains() { return false; }
  };
  return el;
}

describe("schedule-chart left temperature axis visibility", () => {
  it("hides left temperature axis and collapses left padding when Vannituba, Elutuba, Magamistuba, and Vallox Target are all deselected", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevResizeObserver = globalThis.ResizeObserver;

    const svg = createChartFakeEl("svg");
    svg.getBoundingClientRect = () => ({ left: 0, width: 820, top: 0, height: 260 });
    const wrap = createChartFakeEl("div");
    const legendEl = createChartFakeEl("div");
    const tooltipEl = createChartFakeEl("div");
    const byId = {
      "schedule-chart": svg,
      "schedule-chart-wrap": wrap,
      "schedule-legend": legendEl,
      "schedule-tooltip": tooltipEl
    };
    globalThis.document = {
      getElementById: (id) => byId[id] || null,
      createElement: (tag) => createChartFakeEl(tag),
      addEventListener() {}
    };
    globalThis.window = { addEventListener() {} };
    globalThis.ResizeObserver = undefined;

    try {
      const { initScheduleChart, renderScheduleChartFromState, invalidateScheduleChart } =
        await import(`../../main/ts/schedule/schedule-chart.ts?temp-axis-test=${Date.now()}`);

      const nowSec = Math.floor(Date.now() / 1000);
      const state = {
        rooms: [
          { id: "vannituba", name: "Vannituba", home: true, setpoint: 24.0 },
          { id: "elutuba", name: "Elutuba", home: true, setpoint: 21.5 },
          { id: "magamistuba", name: "Magamistuba", home: true, setpoint: 20.0 }
        ],
        timers: [],
        valloxTempTimers: [
          { id: 1, enabled: true, targetTempC: 18.0, hour: 7, minute: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"] }
        ],
        connections: { vallox: { homeTargetTempC: 18.0 } },
        roomTempLog: [
          { ts: nowSec - 600, vannituba: 24.1, elutuba: 21.4, magamistuba: 20.1, fanPct: 48, co2Ppm: 620 },
          { ts: nowSec, vannituba: 24.2, elutuba: 21.5, magamistuba: 20.2, fanPct: 52, co2Ppm: 680 }
        ]
      };

      initScheduleChart(() => state);
      invalidateScheduleChart();
      renderScheduleChartFromState(state);

      const chip = (id) => legendEl.children.find((el) => el.dataset.legendId === id);
      const hasTempAxisLabels = () => /<text class="chart-axis-text"[^>]*>\d+°<\/text>/.test(svg.innerHTML);
      const hasFanAxisLabels = () => /chart-axis-text-pct/.test(svg.innerHTML);
      const hasCo2AxisLabels = () => /chart-axis-text-co2/.test(svg.innerHTML);
      const hourX = (label) => {
        const m = svg.innerHTML.match(new RegExp(`<text class="chart-axis-text" x="([^"]+)"[^>]*>${label}</text>`));
        return m ? Number(m[1]) : null;
      };

      // Initially all 4 temperature series are selected -> left temperature axis is visible with padL = 26, padR = 64
      assert.equal(hasTempAxisLabels(), true);
      assert.equal(hourX("00:00"), 26);
      assert.equal(hourX("24:00"), 820 - 64);
      assert.equal(hasFanAxisLabels(), true);
      assert.equal(hasCo2AxisLabels(), true);

      // Deselect Vannituba, Elutuba, Magamistuba -> Vallox Target still selected, so temp axis remains visible
      chip("vannituba").click();
      chip("elutuba").click();
      chip("magamistuba").click();
      assert.equal(hasTempAxisLabels(), true, "Vallox Target alone must keep temperature axis visible");
      assert.equal(hourX("00:00"), 26);

      // Deselect Vallox Target -> none of the 4 temperature series are selected (even though Readings, Fan %, CO2 are still on)
      chip("vallox-target").click();
      assert.equal(hasTempAxisLabels(), false, "Temperature axis labels must be hidden when no temperature datapoint is selected");
      assert.equal(hourX("00:00"), 6, "Left padding must collapse to 6px when temperature axis is hidden");
      assert.equal(hourX("24:00"), 820 - 64);
      assert.equal(hasFanAxisLabels(), true, "Fan % right axis remains visible");
      assert.equal(hasCo2AxisLabels(), true, "CO2 right axis remains visible");
      assert.match(svg.innerHTML, /<line class="chart-grid" x1="6"/, "Horizontal grid lines start at collapsed padL=6");

      // Deselect Fan % while CO2 remains on -> padR shrinks to 32 and horizontal grid lines align cleanly with CO2 ticks
      chip("fan-pct").click();
      assert.equal(hasTempAxisLabels(), false);
      assert.equal(hasFanAxisLabels(), false);
      assert.equal(hasCo2AxisLabels(), true);
      assert.equal(hourX("00:00"), 6);
      assert.equal(hourX("24:00"), 820 - 32);
      assert.match(svg.innerHTML, /<line class="chart-grid" x1="6"/);

      // Deselect CO2 as well -> no axes visible, padL/padR both 6, top/bottom grid borders still drawn
      chip("co2-ppm").click();
      assert.equal(hasTempAxisLabels(), false);
      assert.equal(hasFanAxisLabels(), false);
      assert.equal(hasCo2AxisLabels(), false);
      assert.equal(hourX("00:00"), 6);
      assert.equal(hourX("24:00"), 820 - 6);
      const horizLines = svg.innerHTML.match(/<line class="chart-grid" x1="6" y1="[^"]+" x2="814"/g) || [];
      assert.equal(horizLines.length, 2, "Top and bottom border grid lines frame plot when no Y-axis is visible");

      // Re-selecting any single room (e.g. Magamistuba) restores the left temperature axis and padL = 26
      chip("magamistuba").click();
      assert.equal(hasTempAxisLabels(), true);
      assert.equal(hourX("00:00"), 26);
      assert.equal(hourX("24:00"), 820 - 6);
    } finally {
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });

  it("uses the same global left and right SVG paddings on narrow mobile widths", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevResizeObserver = globalThis.ResizeObserver;

    const svg = createChartFakeEl("svg");
    svg.getBoundingClientRect = () => ({ left: 0, width: 820, top: 0, height: 260 });
    const wrap = createChartFakeEl("div");
    wrap.clientWidth = 346;
    wrap.clientHeight = 220;
    const legendEl = createChartFakeEl("div");
    const tooltipEl = createChartFakeEl("div");
    const byId = {
      "schedule-chart": svg,
      "schedule-chart-wrap": wrap,
      "schedule-legend": legendEl,
      "schedule-tooltip": tooltipEl
    };
    globalThis.document = {
      getElementById: (id) => byId[id] || null,
      createElement: (tag) => createChartFakeEl(tag),
      addEventListener() {}
    };
    globalThis.window = { addEventListener() {} };
    globalThis.ResizeObserver = undefined;

    try {
      const { initScheduleChart, renderScheduleChartFromState, invalidateScheduleChart } =
        await import(`../../main/ts/schedule/schedule-chart.ts?mobile-pad-test=${Date.now()}`);

      const nowSec = Math.floor(Date.now() / 1000);
      const state = {
        rooms: [{ id: "elutuba", name: "Elutuba", home: true, setpoint: 21.5 }],
        timers: [],
        valloxTempTimers: [],
        connections: { vallox: null },
        roomTempLog: [
          { ts: nowSec - 600, elutuba: 21.4, fanPct: 48, co2Ppm: 620 },
          { ts: nowSec, elutuba: 21.5, fanPct: 52, co2Ppm: 680 }
        ]
      };

      initScheduleChart(() => state);
      invalidateScheduleChart();
      renderScheduleChartFromState(state);

      const chip = (id) => legendEl.children.find((el) => el.dataset.legendId === id);
      const hourX = (label) => {
        const m = svg.innerHTML.match(new RegExp(`<text class="chart-axis-text" x="([^"]+)"[^>]*>${label}</text>`));
        return m ? Number(m[1]) : null;
      };

      // Compact with temp + Fan % + CO2: padL = 26, padR = 32 + 32 = 64 -> plot spans 26..282
      assert.equal(hourX("00:00"), 26);
      assert.equal(hourX("24:00"), 346 - 64);

      // Hide both right axes: padR collapses to compact sidePad = 6 -> plot spans 26..340
      chip("fan-pct").click();
      chip("co2-ppm").click();
      assert.equal(hourX("00:00"), 26);
      assert.equal(hourX("24:00"), 346 - 6);

      // Also hide Elutuba: padL collapses to compact sidePad = 6 -> plot spans 6..340
      chip("elutuba").click();
      assert.equal(hourX("00:00"), 6);
      assert.equal(hourX("24:00"), 346 - 6);
    } finally {
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });
});

describe("Heating Finetune Control mode Ghost Curve cutoff", () => {
  it("resolves cutoff only for Today in Control mode with matching predictionDate", () => {
    const nowMs = Date.UTC(2026, 2, 15, 7, 0, 0); // 2026-03-15 09:00 Europe/Tallinn
    const baseFt = {
      enabled: true,
      controlMode: true,
      waitingForCycle: false,
      predictionDate: "2026-03-15",
      controlCutoffMin: 560,
      controlCutoffTime: "09:20",
      controlCutoffTriggered: false,
      currentScheduledEndMin: 645,
      currentScheduledEndTime: "10:45"
    };

    const upcoming = resolveFinetuneControlCutoff(baseFt, true, nowMs, "Europe/Tallinn");
    assert.deepEqual(upcoming, {
      min: 560,
      scheduledMin: 560,
      timeLabel: "09:20",
      scheduledTimeLabel: "09:20",
      triggered: false,
      isSkip: false,
      scheduledEndMin: 645,
      savedMinutes: 85
    });

    // Triggered with retried execution time uses executed time
    const triggered = resolveFinetuneControlCutoff(
      { ...baseFt, controlCutoffTriggered: true, controlCutoffExecutedTime: "09:25" },
      true,
      nowMs,
      "Europe/Tallinn"
    );
    assert.equal(triggered?.triggered, true);
    assert.equal(triggered?.min, 565);
    assert.equal(triggered?.timeLabel, "09:25");
    assert.equal(triggered?.scheduledTimeLabel, "09:20");
    assert.equal(triggered?.savedMinutes, 80);

    // Skip heating at 05:30
    const skip = resolveFinetuneControlCutoff(
      { ...baseFt, controlCutoffMin: 330, controlCutoffTime: "05:30", controlCutoffTriggered: true, controlCutoffExecutedTime: "05:30" },
      true,
      nowMs,
      "Europe/Tallinn"
    );
    assert.equal(skip?.isSkip, true);
    assert.equal(skip?.min, 330);

    // Cutoff later than scheduled end has savedMinutes = null
    const extended = resolveFinetuneControlCutoff(
      { ...baseFt, controlCutoffMin: 700, controlCutoffTime: "11:40" },
      true,
      nowMs,
      "Europe/Tallinn"
    );
    assert.equal(extended?.savedMinutes, null);

    // Hidden in Observe mode, disabled, waiting, non-today, or stale date
    assert.equal(resolveFinetuneControlCutoff({ ...baseFt, controlMode: false }, true, nowMs, "Europe/Tallinn"), null);
    assert.equal(resolveFinetuneControlCutoff({ ...baseFt, enabled: false }, true, nowMs, "Europe/Tallinn"), null);
    assert.equal(resolveFinetuneControlCutoff({ ...baseFt, waitingForCycle: true }, true, nowMs, "Europe/Tallinn"), null);
    assert.equal(resolveFinetuneControlCutoff(baseFt, false, nowMs, "Europe/Tallinn"), null);
    assert.equal(resolveFinetuneControlCutoff({ ...baseFt, predictionDate: "2026-03-14" }, true, nowMs, "Europe/Tallinn"), null);
  });

  it("splits schedule segments cleanly mid-segment and on exact boundaries", () => {
    const segs = [
      { start: 0, end: 330, temp: 20.0, label: "Night", isManual: false },
      { start: 330, end: 645, temp: 23.0, label: "Heat", isManual: false },
      { start: 645, end: 1440, temp: 20.0, label: "Day", isManual: false }
    ];

    const mid = splitSegmentsAtMinute(segs, 560);
    assert.deepEqual(
      mid.before.map((s) => [s.start, s.end, s.temp]),
      [[0, 330, 20.0], [330, 560, 23.0]]
    );
    assert.deepEqual(
      mid.after.map((s) => [s.start, s.end, s.temp]),
      [[560, 645, 23.0], [645, 1440, 20.0]]
    );

    const exact = splitSegmentsAtMinute(segs, 330);
    assert.deepEqual(
      exact.before.map((s) => [s.start, s.end, s.temp]),
      [[0, 330, 20.0]]
    );
    assert.deepEqual(
      exact.after.map((s) => [s.start, s.end, s.temp]),
      [[330, 645, 23.0], [645, 1440, 20.0]]
    );
  });

  it("renders Elutuba Ghost Curve and filling dot in Control mode, coupled to Elutuba legend pill", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevResizeObserver = globalThis.ResizeObserver;

    const svg = createChartFakeEl("svg");
    svg.getBoundingClientRect = () => ({ left: 0, width: 820, top: 0, height: 260 });
    const wrap = createChartFakeEl("div");
    wrap.clientWidth = 820;
    wrap.clientHeight = 260;
    const legendEl = createChartFakeEl("div");
    const tooltipEl = createChartFakeEl("div");
    const byId = {
      "schedule-chart": svg,
      "schedule-chart-wrap": wrap,
      "schedule-legend": legendEl,
      "schedule-tooltip": tooltipEl
    };
    globalThis.document = {
      getElementById: (id) => byId[id] || null,
      createElement: (tag) => createChartFakeEl(tag),
      addEventListener() {}
    };
    globalThis.window = { addEventListener() {} };
    globalThis.ResizeObserver = undefined;

    try {
      const { initScheduleChart, renderScheduleChartFromState, invalidateScheduleChart } =
        await import(`../../main/ts/schedule/schedule-chart.ts?finetune-ghost-test=${Date.now()}`);

      const tz = "Europe/Tallinn";
      const p = getZonedParts(Date.now(), tz);
      const todayStr = `${p.year}-${String(p.month).padStart(2, "0")}-${String(p.day).padStart(2, "0")}`;

      let state = {
        server: { timeZone: tz },
        rooms: [
          { id: "vannituba", name: "Vannituba", home: true, setpoint: 22.0 },
          { id: "elutuba", name: "Elutuba", home: true, setpoint: 23.0 }
        ],
        timers: [
          { id: 1, enabled: true, roomId: "elutuba", dpt: "9.001", targetValue: 23.0, hour: 5, minute: 30, second: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], description: "Morning" },
          { id: 2, enabled: true, roomId: "elutuba", dpt: "9.001", targetValue: 20.0, hour: 10, minute: 45, second: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], description: "Day" }
        ],
        valloxTempTimers: [],
        connections: { vallox: null },
        roomTempLog: [],
        apartment: {
          heatingFinetune: {
            enabled: true,
            controlMode: true,
            waitingForCycle: false,
            predictionDate: todayStr,
            controlCutoffMin: 560,
            controlCutoffTime: "09:20",
            controlCutoffTriggered: false,
            currentScheduledEndMin: 645,
            currentScheduledEndTime: "10:45"
          }
        }
      };

      initScheduleChart(() => state);
      invalidateScheduleChart();
      renderScheduleChartFromState(state);

      // Upcoming Control cutoff: Ghost curve + hollow dot + 09:20 pill (no "STOP " prefix)
      assert.match(svg.innerHTML, /class="chart-finetune-ghost"/);
      assert.match(svg.innerHTML, /class="chart-finetune-cutoff" data-cutoff-min="560"/);
      assert.match(svg.innerHTML, /class="chart-finetune-dot"[^>]*fill="var\(--bg-elev\)"/);
      assert.match(svg.innerHTML, /<text class="chart-finetune-tag"[^>]*>09:20<\/text>/);

      // Triggered Control cutoff: dot fills with --finetune and pill displays HH:MM without checkmark or "STOP "
      state = {
        ...state,
        rooms: [
          { id: "vannituba", name: "Vannituba", home: true, setpoint: 22.0 },
          { id: "elutuba", name: "Elutuba", home: false, setpoint: 23.0 }
        ],
        apartment: {
          heatingFinetune: {
            ...state.apartment.heatingFinetune,
            controlCutoffTriggered: true,
            controlCutoffExecutedTime: "09:20"
          }
        }
      };
      renderScheduleChartFromState(state);
      assert.match(svg.innerHTML, /class="chart-finetune-dot is-triggered"[^>]*fill="var\(--finetune\)"/);
      assert.match(svg.innerHTML, /<text class="chart-finetune-tag"[^>]*>09:20<\/text>/);
      assert.doesNotMatch(svg.innerHTML, /✓/);

      // Hover/tap legend after triggered cutoff displays "Away" without checkmark or "-Xm vs HH:MM"
      wrap.dispatch("pointerdown", { pointerType: "mouse", clientX: 500 });
      assert.match(tooltipEl.innerHTML, /Finetune Control/);
      assert.match(tooltipEl.innerHTML, /<span class="st-val">Away<\/span>/);
      assert.match(tooltipEl.innerHTML, /<div class="st-src">Elutuba → Away at 09:20<\/div>/);
      assert.doesNotMatch(tooltipEl.innerHTML, /✓/);
      assert.doesNotMatch(tooltipEl.innerHTML, /m vs /);

      // Skip cutoff keeps the "SKIP " prefix in the pill
      state = {
        ...state,
        apartment: {
          heatingFinetune: {
            ...state.apartment.heatingFinetune,
            controlCutoffMin: 330,
            controlCutoffTime: "05:30",
            controlCutoffExecutedTime: "05:30"
          }
        }
      };
      renderScheduleChartFromState(state);
      assert.match(svg.innerHTML, /<text class="chart-finetune-tag"[^>]*>SKIP 05:30<\/text>/);

      // Toggling Elutuba legend pill off hides the Ghost Curve and cutoff marker
      const elChip = legendEl.children.find((el) => el.dataset.legendId === "elutuba");
      assert.ok(elChip, "Elutuba legend chip should exist");
      elChip.click();
      assert.doesNotMatch(svg.innerHTML, /chart-finetune-ghost/);
      assert.doesNotMatch(svg.innerHTML, /chart-finetune-cutoff/);

      // Toggling Elutuba back on restores the cutoff marker
      elChip.click();
      assert.match(svg.innerHTML, /chart-finetune-cutoff/);

      // Observe mode does NOT render the cutoff marker or Ghost Curve
      state = {
        ...state,
        apartment: {
          heatingFinetune: {
            ...state.apartment.heatingFinetune,
            controlMode: false
          }
        }
      };
      renderScheduleChartFromState(state);
      assert.doesNotMatch(svg.innerHTML, /chart-finetune-ghost/);
      assert.doesNotMatch(svg.innerHTML, /chart-finetune-cutoff/);
    } finally {
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });

  it("does not rebuild SVG on same-minute re-renders when a room has an active manual override", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevResizeObserver = globalThis.ResizeObserver;

    let svgWrites = 0;
    const baseSvg = createChartFakeEl("svg");
    let rawSvgHtml = "";
    Object.defineProperty(baseSvg, "innerHTML", {
      get() { return rawSvgHtml; },
      set(v) {
        svgWrites++;
        rawSvgHtml = String(v);
      }
    });
    baseSvg.getBoundingClientRect = () => ({ left: 0, width: 820, top: 0, height: 260 });
    const wrap = createChartFakeEl("div");
    const legendEl = createChartFakeEl("div");
    const tooltipEl = createChartFakeEl("div");
    const byId = {
      "schedule-chart": baseSvg,
      "schedule-chart-wrap": wrap,
      "schedule-legend": legendEl,
      "schedule-tooltip": tooltipEl
    };
    globalThis.document = {
      getElementById: (id) => byId[id] || null,
      createElement: (tag) => createChartFakeEl(tag),
      addEventListener() {}
    };
    globalThis.window = { addEventListener() {} };
    globalThis.ResizeObserver = undefined;

    try {
      const { initScheduleChart, renderScheduleChartFromState, invalidateScheduleChart } =
        await import(`../../main/ts/schedule/schedule-chart.ts?override-cache-test=${Date.now()}`);

      const state = {
        server: { timeZone: "Europe/Tallinn" },
        rooms: [
          // Setpoint 24.5 differs from scheduled 20.0 -> creates an active manual override segment
          { id: "elutuba", name: "Elutuba", home: true, setpoint: 24.5 }
        ],
        timers: [
          { id: 1, enabled: true, roomId: "elutuba", dpt: "9.001", targetValue: 20.0, hour: 0, minute: 0, second: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], description: "Base" }
        ],
        valloxTempTimers: [],
        connections: { vallox: null },
        roomTempLog: []
      };

      initScheduleChart(() => state);
      invalidateScheduleChart();
      renderScheduleChartFromState(state);
      assert.equal(svgWrites, 1);

      // Re-rendering with unchanged state within the same minute must hit the cache
      renderScheduleChartFromState(state);
      renderScheduleChartFromState(state);
      assert.equal(svgWrites, 1, "Same-minute re-renders with manual override must not rebuild SVG");
    } finally {
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });
});

describe("schedule-tooltip hover throttling and layout-thrash prevention", () => {
  it("throttles pointermove via rAF, skips DOM rebuilds within the same snapped minute, avoids offsetWidth with ResizeObserver, and cancels on pointerleave", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevRaf = globalThis.requestAnimationFrame;
    const prevCaf = globalThis.cancelAnimationFrame;
    const prevResizeObserver = globalThis.ResizeObserver;

    const rafQueue = new Map();
    let nextRafId = 1;
    let cancelledRafs = 0;
    let resizeObserverCb = null;

    globalThis.requestAnimationFrame = (cb) => {
      const id = nextRafId++;
      rafQueue.set(id, cb);
      return id;
    };
    globalThis.cancelAnimationFrame = (id) => {
      if (rafQueue.delete(id)) cancelledRafs++;
    };
    globalThis.ResizeObserver = class FakeResizeObserver {
      constructor(cb) {
        resizeObserverCb = cb;
      }
      observe() {}
      disconnect() {}
    };

    const wrap = createChartFakeEl("div");
    const svg = createChartFakeEl("svg");
    const hoverLayer = createChartFakeEl("g");
    const tooltip = createChartFakeEl("div");
    tooltip.classList.add("hidden");

    let rectReads = 0;
    let hoverHtmlWrites = 0;
    let tooltipHtmlWrites = 0;
    let offsetWidthReads = 0;

    svg.getBoundingClientRect = () => {
      rectReads++;
      return { left: 0, width: 820, top: 0, height: 260 };
    };
    svg.querySelector = (sel) => (sel === "#chart-hover-layer" ? hoverLayer : null);

    let rawHoverHtml = "";
    Object.defineProperty(hoverLayer, "innerHTML", {
      get() { return rawHoverHtml; },
      set(v) {
        hoverHtmlWrites++;
        rawHoverHtml = String(v);
      }
    });
    let rawTooltipHtml = "";
    Object.defineProperty(tooltip, "innerHTML", {
      get() { return rawTooltipHtml; },
      set(v) {
        tooltipHtmlWrites++;
        rawTooltipHtml = String(v);
      }
    });
    Object.defineProperty(tooltip, "offsetWidth", {
      get() {
        offsetWidthReads++;
        return 220;
      }
    });

    globalThis.document = { addEventListener() {} };
    globalThis.window = { addEventListener() {} };

    try {
      const { createScheduleHoverController } = await import("../../main/ts/schedule/schedule-tooltip.ts");
      const scale = {
        W: 820,
        H: 260,
        padL: 26,
        padR: 6,
        padT: 20,
        padB: 26,
        plotW: 788,
        plotH: 214,
        showTempAxis: true,
        yMin: 18,
        yMax: 25,
        xOf: (min) => 26 + (min / 1440) * 788,
        yOf: (temp) => 20 + ((25 - temp) / 7) * 214,
        showFanAxis: false,
        fanAxisX: 814,
        pctMin: 0,
        pctMax: 100,
        pctStep: 20,
        showCo2Axis: false,
        co2AxisX: 814,
        co2Min: 400,
        co2Max: 1000,
        co2Step: 200
      };
      const ctx = {
        scale,
        selectedDay: "mon",
        actualHidden: true,
        visible: [{
          room: { id: "elutuba", name: "Elutuba" },
          timerCount: 1,
          scheduledSegments: [{ start: 0, end: 1440, temp: 21.5, label: "All day", isManual: false }],
          effectiveSegments: [{ start: 0, end: 1440, temp: 21.5, label: "All day", isManual: false }],
          transitions: [],
          tempSeries: { roomId: "elutuba", points: [], runs: [] },
          color: "#f09a1e",
          hidden: false
        }],
        actualCoolingWindows: [],
        cellPoints: [],
        valloxHeatingWindows: [],
        valloxHeatingPoints: [],
        fanPctPoints: [],
        co2Points: []
      };

      const controller = createScheduleHoverController({ wrap, svg, tooltip, getContext: () => ctx });

      // 1. Burst of rapid pointermove events schedules only 1 rAF
      wrap.dispatch("pointermove", { pointerType: "mouse", clientX: 200 });
      wrap.dispatch("pointermove", { pointerType: "mouse", clientX: 200.5 });
      wrap.dispatch("pointermove", { pointerType: "mouse", clientX: 201 });
      assert.equal(rafQueue.size, 1, "Rapid pointermove burst must coalesce into one rAF");
      assert.equal(tooltipHtmlWrites, 0, "Hover DOM must not mutate synchronously on pointermove");

      // Run frame -> renders once using translate3d and zero forced offsetWidth reads
      for (const [id, cb] of [...rafQueue.entries()]) {
        rafQueue.delete(id);
        cb();
      }
      assert.equal(rectReads, 1);
      assert.equal(hoverHtmlWrites, 1);
      assert.equal(tooltipHtmlWrites, 1);
      assert.equal(offsetWidthReads, 0, "Must never read offsetWidth when ResizeObserver is available");
      assert.match(tooltip.style.transform, /^translate3d\(\d+px, 0, 0\)$/);
      assert.equal(tooltip.classList.contains("hidden"), false);

      // 2. Tiny move staying within the same snapped 5-minute bucket (201 -> 202 both snap to 320m) skips innerHTML & rect read
      const transformBefore = tooltip.style.transform;
      wrap.dispatch("pointermove", { pointerType: "mouse", clientX: 202 });
      for (const [id, cb] of [...rafQueue.entries()]) {
        rafQueue.delete(id);
        cb();
      }
      assert.equal(rectReads, 1, "Cached SVG rect must be reused during continuous hover");
      assert.equal(hoverHtmlWrites, 1, "Same snapped minute must skip hoverLayer.innerHTML");
      assert.equal(tooltipHtmlWrites, 1, "Same snapped minute must skip tooltip.innerHTML");
      assert.notEqual(tooltip.style.transform, transformBefore, "Tooltip transform still tracks cursor smoothly");

      // 3. ResizeObserver width measurement repositions tooltip when on right side without forced layout
      wrap.dispatch("pointermove", { pointerType: "mouse", clientX: 600 });
      for (const [id, cb] of [...rafQueue.entries()]) {
        rafQueue.delete(id);
        cb();
      }
      assert.equal(hoverHtmlWrites, 2);
      assert.equal(tooltipHtmlWrites, 2);
      const transformBeforeResize = tooltip.style.transform;
      resizeObserverCb([{ borderBoxSize: [{ inlineSize: 260 }], contentRect: { width: 260 } }]);
      assert.notEqual(tooltip.style.transform, transformBeforeResize, "ResizeObserver width updates left placement");
      assert.equal(offsetWidthReads, 0);

      // 4. refreshHover forces SVG + tooltip rebuild cleanly
      assert.equal(controller.refreshHover(), true);
      assert.equal(hoverHtmlWrites, 3);
      assert.equal(tooltipHtmlWrites, 3);

      // 5. pointerleave cancels pending rAF and hides tooltip permanently
      wrap.dispatch("pointermove", { pointerType: "mouse", clientX: 300 });
      assert.equal(rafQueue.size, 1);
      wrap.dispatch("pointerleave", { pointerType: "mouse" });
      assert.equal(rafQueue.size, 0, "pointerleave must cancel pending rAF");
      assert.equal(cancelledRafs, 1);
      assert.equal(tooltip.classList.contains("hidden"), true);
    } finally {
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.requestAnimationFrame = prevRaf;
      globalThis.cancelAnimationFrame = prevCaf;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });
});

describe("schedule-data incremental day-log cache merging", () => {
  it("merges live single-bucket, multi-bucket, gap, interior, field-removal, and DST deltas identically to full scans", () => {
    const rooms = ["vannituba", "elutuba", "magamistuba"];
    const tz = "Europe/Tallinn";
    // 2026-10-25 (DST fall-back Sunday in Europe/Tallinn) at 16:00 UTC (18:00 EET)
    const nowMs = Date.parse("2026-10-25T16:00:00Z");
    const t0 = Math.floor(Date.parse("2026-10-25T00:00:00Z") / 1000); // 03:00 EEST -> crosses 04:00->03:00 fall-back
    const satNoon = Math.floor(Date.parse("2026-10-24T10:00:00Z") / 1000);

    let log = [
      { ts: satNoon, vannituba: 22.0, elutuba: 20.5, magamistuba: 19.5, cellBypass: false, valloxHeating: false, fanPct: 40, co2Ppm: 500 },
      { ts: t0, vannituba: 22.1, elutuba: 20.6, magamistuba: 19.6, cellBypass: false, valloxHeating: false, fanPct: 42, co2Ppm: 520 },
      { ts: t0 + 600, vannituba: 22.2, elutuba: 20.6, magamistuba: 19.6, cellBypass: false, valloxHeating: false, fanPct: 42, co2Ppm: 530 }
    ];

    // 1. Initial cache build
    let res = updateScheduleDayLogCache(null, log, rooms, "sun", "sun", nowMs, tz);
    assert.equal(res.fullRebuild, true);
    assert.equal(res.changed, true);
    assert.deepEqual(res.cache.data, buildScheduleDayLogData(log, rooms, "sun", nowMs, tz));

    // 2. Same log reference -> pure no-op
    const prevDataRef = res.cache.data;
    res = updateScheduleDayLogCache(res.cache, log, rooms, "sun", "sun", nowMs, tz);
    assert.equal(res.fullRebuild, false);
    assert.equal(res.changed, false);
    assert.equal(res.cache.data, prevDataRef);

    // 3. In-place tail update where ONLY co2Ppm changed -> preserves untouched series refs
    const prevRoomsMap = res.cache.data.roomTempSeries;
    const prevFanSeries = res.cache.data.fanPctSeries;
    const prevCellSeries = res.cache.data.cellSeries;
    const prevHeatingSeries = res.cache.data.valloxHeatingSeries;
    log = applyRoomTempLogUpdate(
      log,
      { sample: { ts: t0 + 600, vannituba: 22.2, elutuba: 20.6, magamistuba: 19.6, cellBypass: false, valloxHeating: false, fanPct: 42, co2Ppm: 545 } },
      nowMs
    );
    res = updateScheduleDayLogCache(res.cache, log, rooms, "sun", "sun", nowMs, tz);
    assert.equal(res.fullRebuild, false);
    assert.equal(res.changed, true);
    assert.equal(res.co2Changed, true);
    assert.equal(res.tempChanged, false);
    assert.equal(res.fanChanged, false);
    assert.equal(res.cellChanged, false);
    assert.equal(res.valloxHeatingChanged, false);
    assert.equal(res.cache.data.roomTempSeries, prevRoomsMap);
    assert.equal(res.cache.data.fanPctSeries, prevFanSeries);
    assert.equal(res.cache.data.cellSeries, prevCellSeries);
    assert.equal(res.cache.data.valloxHeatingSeries, prevHeatingSeries);
    assert.deepEqual(res.cache.data, buildScheduleDayLogData(log, rooms, "sun", nowMs, tz));

    // 4. Multiple chained deltas (spanning DST fall-back + >20m gap + cellBypass & valloxHeating flip) before cache sync
    for (let i = 2; i <= 8; i++) {
      log = applyRoomTempLogUpdate(
        log,
        {
          sample: {
            ts: t0 + i * 600,
            vannituba: 22.2 + i * 0.1,
            elutuba: 20.7,
            magamistuba: 19.6,
            cellBypass: i === 4 || i === 5,
            valloxHeating: i === 6,
            fanPct: 45 + i,
            co2Ppm: 550 + i * 10
          }
        },
        nowMs
      );
    }
    // Add a >20m outage gap sample
    log = applyRoomTempLogUpdate(
      log,
      { sample: { ts: t0 + 14 * 600, vannituba: 23.0, elutuba: 21.0, fanPct: 60, co2Ppm: 680 } },
      nowMs
    );
    res = updateScheduleDayLogCache(res.cache, log, rooms, "sun", "sun", nowMs, tz);
    assert.equal(res.fullRebuild, false);
    assert.equal(res.changed, true);
    assert.equal(res.tempChanged, true);
    assert.equal(res.cellChanged, true);
    assert.equal(res.valloxHeatingChanged, true);
    assert.equal(res.fanChanged, true);
    assert.equal(res.co2Changed, true);
    assert.deepEqual(res.cache.data, buildScheduleDayLogData(log, rooms, "sun", nowMs, tz));

    // 5. Out-of-order interior insert + tail field removal (fanPct becomes invalid 0 -> still valid 0, co2Ppm removed)
    log = applyRoomTempLogUpdate(
      log,
      {
        samples: [
          { ts: t0 + 10 * 600, vannituba: 22.8, elutuba: 20.9, fanPct: 55, co2Ppm: 640 },
          { ts: t0 + 14 * 600, vannituba: 23.0, elutuba: 21.0, fanPct: 60 } // co2Ppm removed on tail
        ]
      },
      nowMs
    );
    res = updateScheduleDayLogCache(res.cache, log, rooms, "sun", "sun", nowMs, tz);
    assert.equal(res.fullRebuild, false);
    assert.equal(res.changed, true);
    assert.deepEqual(res.cache.data, buildScheduleDayLogData(log, rooms, "sun", nowMs, tz));

    // 6. Full snapshot replacement (unlinked array) cleanly falls back to full rebuild
    const snapshot = [{ ts: t0 + 15 * 600, vannituba: 23.5, co2Ppm: 700 }];
    res = updateScheduleDayLogCache(res.cache, snapshot, rooms, "sun", "sun", nowMs, tz);
    assert.equal(res.fullRebuild, true);
    assert.equal(res.changed, true);
    assert.deepEqual(res.cache.data, buildScheduleDayLogData(snapshot, rooms, "sun", nowMs, tz));
  });

  it("skips series work when viewing a past day while today receives live deltas, unless a new global presence flag appears", () => {
    const rooms = ["vannituba", "elutuba", "magamistuba"];
    const tz = "Europe/Tallinn";
    const nowMs = Date.parse("2026-12-22T14:00:00Z"); // Tue
    const monNoon = Math.floor(Date.parse("2026-12-21T10:00:00Z") / 1000);
    const tueNoon = Math.floor(Date.parse("2026-12-22T10:00:00Z") / 1000);

    let log = [
      { ts: monNoon, vannituba: 23.0, elutuba: 21.0, fanPct: 45 },
      { ts: tueNoon, vannituba: 23.1, elutuba: 21.1, fanPct: 46 }
    ];

    // Viewing Monday (past day) while today is Tuesday
    let res = updateScheduleDayLogCache(null, log, rooms, "mon", "tue", nowMs, tz);
    assert.equal(res.fullRebuild, true);
    assert.equal(res.cache.data.hasCo2Log, false);
    const monDataBefore = res.cache.data;

    // Live delta arrives for Tuesday (Today) without any new presence flags -> zero change for Monday
    log = applyRoomTempLogUpdate(
      log,
      { sample: { ts: tueNoon + 600, vannituba: 23.2, elutuba: 21.2, fanPct: 48 } },
      nowMs
    );
    res = updateScheduleDayLogCache(res.cache, log, rooms, "mon", "tue", nowMs, tz);
    assert.equal(res.fullRebuild, false);
    assert.equal(res.changed, false);
    assert.equal(res.cache.data, monDataBefore);

    // Live delta arrives for Tuesday introducing CO2 for the first time -> presenceChanged flips hasCo2Log
    log = applyRoomTempLogUpdate(
      log,
      { sample: { ts: tueNoon + 600, vannituba: 23.2, elutuba: 21.2, fanPct: 48, co2Ppm: 580 } },
      nowMs
    );
    res = updateScheduleDayLogCache(res.cache, log, rooms, "mon", "tue", nowMs, tz);
    assert.equal(res.fullRebuild, false);
    assert.equal(res.changed, true);
    assert.equal(res.presenceChanged, true);
    assert.equal(res.cache.data.hasCo2Log, true);
    assert.deepEqual(res.cache.data, buildScheduleDayLogData(log, rooms, "mon", nowMs, tz));
  });
});

describe("schedule-chart layered SVG patching and cache reuse", () => {
  function createLayeredFakeSvg() {
    const svg = createChartFakeEl("svg");
    svg.getBoundingClientRect = () => ({ left: 0, width: 820, top: 0, height: 260 });
    let fullWrites = 0;
    let rawHtml = "";
    const layerIds = [
      "chart-grid-layer",
      "chart-bands-layer",
      "chart-schedules-layer",
      "chart-readings-layer",
      "chart-fan-layer",
      "chart-co2-layer",
      "chart-cutoff-layer",
      "chart-now-layer",
      "chart-hover-layer"
    ];
    const layers = new Map();
    const layerWriteCounts = new Map();

    const extractLayerInner = (html, id) => {
      const m = html.match(new RegExp(`<g id="${id}"[^>]*>([\\s\\S]*?)</g>`));
      return m ? m[1] : "";
    };

    for (const id of layerIds) {
      const g = createChartFakeEl("g");
      let gHtml = "";
      layerWriteCounts.set(id, 0);
      Object.defineProperty(g, "innerHTML", {
        get() { return gHtml; },
        set(v) {
          layerWriteCounts.set(id, (layerWriteCounts.get(id) || 0) + 1);
          gHtml = String(v);
        }
      });
      layers.set(id, g);
    }

    Object.defineProperty(svg, "innerHTML", {
      get() { return rawHtml; },
      set(v) {
        fullWrites++;
        rawHtml = String(v);
        for (const id of layerIds) {
          const g = layers.get(id);
          // Sync initial layer contents without counting as incremental patch writes
          const prevCount = layerWriteCounts.get(id);
          g.innerHTML = extractLayerInner(rawHtml, id);
          layerWriteCounts.set(id, prevCount);
        }
      }
    });
    svg.querySelector = (sel) => {
      if (typeof sel === "string" && sel.startsWith("#")) {
        return layers.get(sel.slice(1)) || null;
      }
      return null;
    };

    return {
      svg,
      layers,
      getFullWrites: () => fullWrites,
      getLayerWrites: (id) => layerWriteCounts.get(id) || 0
    };
  }

  it("patches only the affected SVG layer on incremental deltas, skips hidden/past-day updates, and rebuilds only when axis domain changes", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevResizeObserver = globalThis.ResizeObserver;

    const layered = createLayeredFakeSvg();
    const wrap = createChartFakeEl("div");
    const legendEl = createChartFakeEl("div");
    const dayPillsEl = createChartFakeEl("div");
    const tooltipEl = createChartFakeEl("div");
    const byId = {
      "schedule-chart": layered.svg,
      "schedule-chart-wrap": wrap,
      "schedule-legend": legendEl,
      "schedule-day-pills": dayPillsEl,
      "schedule-tooltip": tooltipEl
    };
    globalThis.document = {
      getElementById: (id) => byId[id] || null,
      createElement: (tag) => createChartFakeEl(tag),
      addEventListener() {}
    };
    globalThis.window = { addEventListener() {} };
    globalThis.ResizeObserver = undefined;

    try {
      const { initScheduleChart, renderScheduleChartFromState, invalidateScheduleChart } =
        await import(`../../main/ts/schedule/schedule-chart.ts?layered-patch-test=${Date.now()}`);

      const nowMs = Date.now();
      const nowSec = Math.floor(nowMs / 600_000) * 600;
      let log = [
        { ts: nowSec - 600, vannituba: 24.0, elutuba: 21.4, magamistuba: 20.0, fanPct: 48, co2Ppm: 500 },
        { ts: nowSec, vannituba: 24.1, elutuba: 21.5, magamistuba: 20.1, fanPct: 50, co2Ppm: 620 }
      ];
      let state = {
        rooms: [
          { id: "vannituba", name: "Vannituba", home: true, setpoint: 24.0, airTemp: 24.1 },
          { id: "elutuba", name: "Elutuba", home: true, setpoint: 21.5, airTemp: 21.5 },
          { id: "magamistuba", name: "Magamistuba", home: false, setpoint: 20.0, airTemp: 20.1 }
        ],
        timers: [],
        valloxTempTimers: [],
        connections: { vallox: { homeTargetTempC: 18.0, outdoorAirTempC: 5.0, rhPct: 42 } },
        roomTempLog: log
      };

      initScheduleChart(() => state);
      invalidateScheduleChart();
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1);

      // 1. Unrelated vallox & room airTemp update -> 0 full writes and 0 layer writes
      state = {
        ...state,
        rooms: state.rooms.map((r) => ({ ...r, airTemp: (r.airTemp || 20) + 0.1 })),
        connections: { vallox: { ...state.connections.vallox, outdoorAirTempC: 4.5, rhPct: 44 } }
      };
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1);
      assert.equal(layered.getLayerWrites("chart-co2-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-readings-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-schedules-layer"), 0);

      // 2. CO2-only delta within existing axis domain -> patches ONLY #chart-co2-layer
      log = applyRoomTempLogUpdate(
        log,
        { sample: { ts: nowSec, vannituba: 24.1, elutuba: 21.5, magamistuba: 20.1, fanPct: 50, co2Ppm: 645 } },
        nowMs
      );
      state = { ...state, roomTempLog: log };
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1, "CO2 delta within domain must not rebuild full SVG");
      assert.equal(layered.getLayerWrites("chart-co2-layer"), 1, "Only CO2 layer must update");
      assert.equal(layered.getLayerWrites("chart-fan-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-readings-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-schedules-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-bands-layer"), 0);

      // 3. Delta updating ONLY hidden Away room (magamistuba) -> 0 layer writes
      log = applyRoomTempLogUpdate(
        log,
        { sample: { ts: nowSec, vannituba: 24.1, elutuba: 21.5, magamistuba: 20.4, fanPct: 50, co2Ppm: 645 } },
        nowMs
      );
      state = { ...state, roomTempLog: log };
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1);
      assert.equal(layered.getLayerWrites("chart-readings-layer"), 0, "Hidden room temp change must not redraw readings");

      // 4. Delta updating visible room (elutuba) within Y domain -> patches ONLY #chart-readings-layer
      log = applyRoomTempLogUpdate(
        log,
        { sample: { ts: nowSec, vannituba: 24.1, elutuba: 21.8, magamistuba: 20.4, fanPct: 50, co2Ppm: 645 } },
        nowMs
      );
      state = { ...state, roomTempLog: log };
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1);
      assert.equal(layered.getLayerWrites("chart-readings-layer"), 1);
      assert.equal(layered.getLayerWrites("chart-co2-layer"), 1);

      // 5. CO2 spike expanding Y-axis domain (645 -> 1600 ppm) -> triggers full SVG rebuild so axis ticks update
      log = applyRoomTempLogUpdate(
        log,
        { sample: { ts: nowSec, vannituba: 24.1, elutuba: 21.8, magamistuba: 20.4, fanPct: 50, co2Ppm: 1600 } },
        nowMs
      );
      state = { ...state, roomTempLog: log };
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 2, "Axis domain expansion must trigger full SVG rebuild");

      // 6. Hide CO2 chip, then receive CO2 delta -> 0 SVG writes while hidden
      const co2Chip = legendEl.children.find((el) => el.dataset.legendId === "co2-ppm");
      assert.ok(co2Chip);
      co2Chip.click();
      const writesAfterHide = layered.getFullWrites();
      const co2LayerWritesAfterHide = layered.getLayerWrites("chart-co2-layer");
      log = applyRoomTempLogUpdate(
        log,
        { sample: { ts: nowSec, vannituba: 24.1, elutuba: 21.8, magamistuba: 20.4, fanPct: 50, co2Ppm: 2200 } },
        nowMs
      );
      state = { ...state, roomTempLog: log };
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), writesAfterHide, "Hidden CO2 spike must not rebuild SVG");
      assert.equal(layered.getLayerWrites("chart-co2-layer"), co2LayerWritesAfterHide, "Hidden CO2 layer must not update");
    } finally {
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });

  it("patches only schedules, cutoffs, and now layers when minute advances during a manual setpoint override", async () => {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevResizeObserver = globalThis.ResizeObserver;
    const prevDateNow = Date.now;

    const layered = createLayeredFakeSvg();
    const wrap = createChartFakeEl("div");
    const legendEl = createChartFakeEl("div");
    const tooltipEl = createChartFakeEl("div");
    const byId = {
      "schedule-chart": layered.svg,
      "schedule-chart-wrap": wrap,
      "schedule-legend": legendEl,
      "schedule-tooltip": tooltipEl
    };
    globalThis.document = {
      getElementById: (id) => byId[id] || null,
      createElement: (tag) => createChartFakeEl(tag),
      addEventListener() {}
    };
    globalThis.window = { addEventListener() {} };
    globalThis.ResizeObserver = undefined;

    let fakeNowMs = Date.parse("2026-12-22T10:00:00Z"); // 12:00 Europe/Tallinn
    Date.now = () => fakeNowMs;

    try {
      const { initScheduleChart, renderScheduleChartFromState, invalidateScheduleChart } =
        await import(`../../main/ts/schedule/schedule-chart.ts?manual-override-layer-test=${fakeNowMs}`);

      const state = {
        server: { timeZone: "Europe/Tallinn" },
        rooms: [{ id: "elutuba", name: "Elutuba", home: true, setpoint: 23.0 }],
        timers: [
          { id: 1, enabled: true, roomId: "elutuba", dpt: "9.001", targetValue: 20.0, hour: 0, minute: 0, second: 0, daysOfWeek: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], description: "Base" }
        ],
        valloxTempTimers: [],
        connections: { vallox: null },
        roomTempLog: [
          { ts: Math.floor(fakeNowMs / 1000) - 600, elutuba: 21.0, fanPct: 45, co2Ppm: 550 }
        ]
      };

      initScheduleChart(() => state);
      invalidateScheduleChart();
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1);

      // Advance clock by 1 minute -> manual override split moves 12:00 -> 12:01 without full SVG rebuild
      fakeNowMs += 60_000;
      renderScheduleChartFromState(state);
      assert.equal(layered.getFullWrites(), 1, "Minute tick with manual override must patch layers instead of full SVG rebuild");
      assert.equal(layered.getLayerWrites("chart-schedules-layer"), 1);
      assert.equal(layered.getLayerWrites("chart-cutoff-layer"), 1);
      assert.equal(layered.getLayerWrites("chart-now-layer"), 1);
      assert.equal(layered.getLayerWrites("chart-readings-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-fan-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-co2-layer"), 0);
      assert.equal(layered.getLayerWrites("chart-bands-layer"), 0);
    } finally {
      Date.now = prevDateNow;
      globalThis.document = prevDocument;
      globalThis.window = prevWindow;
      globalThis.ResizeObserver = prevResizeObserver;
    }
  });
});
