import { describe, it } from "node:test";
import assert from "node:assert/strict";

// Provide minimal browser globals so schedule-chart.js can be imported directly under Node.
globalThis.document ??= {
  getElementById: () => null,
  querySelectorAll: () => []
};

const {
  areaPathFromSegments,
  buildCoolingSchedule,
  buildRoomSchedule,
  buildValloxTempSchedule,
  coolingAtMinute,
  fmtMinutes,
  stepPathFromSegments,
  valueAtMinute
} = await import("../../main/resources/static/js/schedule-chart.js");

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

  it("builds Cooling schedule windows including midnight carry-over and filters disabled timers", () => {
    const coolingTimers = [
      { id: 1, enabled: true, description: "Late Sun Cool", durationMinutes: 35, hour: 23, minute: 40, daysOfWeek: ["sun"] },
      { id: 2, enabled: true, description: "Mon Evening", durationMinutes: 25, hour: 21, minute: 30, daysOfWeek: ["mon"] },
      { id: 3, enabled: false, description: "Disabled", durationMinutes: 20, hour: 12, minute: 0, daysOfWeek: ["mon"] }
    ];

    const sunWindows = buildCoolingSchedule(coolingTimers, "sun");
    assert.equal(sunWindows.length, 1);
    assert.equal(sunWindows[0].start, 23 * 60 + 40);
    assert.equal(sunWindows[0].end, 1440);
    assert.equal(sunWindows[0].isCarryOver, false);

    const monWindows = buildCoolingSchedule(coolingTimers, "mon");
    assert.equal(monWindows.length, 2);
    // Carry-over from Sunday 23:40 + 35min -> 00:00..00:15 on Monday
    assert.equal(monWindows[0].start, 0);
    assert.equal(monWindows[0].end, 15);
    assert.equal(monWindows[0].isCarryOver, true);
    // Monday 21:30 + 25min -> 21:30..21:55
    assert.equal(monWindows[1].start, 21 * 60 + 30);
    assert.equal(monWindows[1].end, 21 * 60 + 55);

    assert.equal(coolingAtMinute(monWindows, 10).length, 1);
    assert.equal(coolingAtMinute(monWindows, 15).length, 0);
    assert.equal(coolingAtMinute(monWindows, 21 * 60 + 45)[0].label, "Mon Evening");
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
});
