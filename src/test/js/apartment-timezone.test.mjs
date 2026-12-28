import { describe, it, afterEach } from "node:test";
import assert from "node:assert/strict";

import {
  formatDateTimeInZone,
  formatTimeInZone,
  getApartmentTimeZone,
  getZonedParts,
  setApartmentTimeZone,
  zonedDateTimeToEpochMs,
  zonedDayKey,
  zonedMinutesOfDay
} from "../../main/ts/core/time.ts";
import {
  refreshPastVacationDraftDates,
  validateVacationDraft
} from "../../main/ts/settings/vacation-mode.ts";
import { findNextTimerInGroup } from "../../main/ts/timers/timer-kinds.ts";
import {
  buildCellStateSeries,
  buildRoomTempSeries
} from "../../main/ts/schedule/schedule-data.ts";

describe("Apartment timezone consistency across Vacation Mode, Timers, and Schedule", () => {
  afterEach(() => {
    setApartmentTimeZone(null);
  });

  it("extracts calendar parts, weekday, minutes, and epoch ms in the apartment timezone", () => {
    // 2026-12-20T22:30:15Z -> Monday 2026-12-21 00:30:15 in Europe/Tallinn (UTC+2),
    // still Sunday 2026-12-20 17:30:15 in America/New_York (UTC-5)
    const instant = new Date("2026-12-20T22:30:15Z");

    const tallinn = getZonedParts(instant, "Europe/Tallinn");
    assert.equal(tallinn.year, 2026);
    assert.equal(tallinn.month, 12);
    assert.equal(tallinn.day, 21);
    assert.equal(tallinn.dayOfWeek, 1); // Monday
    assert.equal(tallinn.hour, 0);
    assert.equal(tallinn.minute, 30);
    assert.equal(tallinn.second, 15);
    assert.equal(zonedDayKey(instant, "Europe/Tallinn"), "mon");
    assert.equal(zonedMinutesOfDay(instant, "Europe/Tallinn"), 30);
    assert.equal(formatDateTimeInZone(instant, "Europe/Tallinn"), "2026-12-21T00:30");
    assert.equal(formatTimeInZone(instant, "Europe/Tallinn"), "00:30:15");

    assert.equal(zonedDayKey(instant, "America/New_York"), "sun");
    assert.equal(zonedMinutesOfDay(instant, "America/New_York"), 17 * 60 + 30);
    assert.equal(formatDateTimeInZone(instant, "America/New_York"), "2026-12-20T17:30");
    assert.equal(formatTimeInZone(instant, "America/New_York"), "17:30:15");

    // Round-trip wall time to epoch ms in Europe/Tallinn (both standard EET +02 and summer EEST +03)
    assert.equal(
      zonedDateTimeToEpochMs("2026-12-21T00:30", "Europe/Tallinn"),
      Date.parse("2026-12-20T22:30:00Z")
    );
    assert.equal(
      zonedDateTimeToEpochMs("2026-07-15T12:00", "Europe/Tallinn"),
      Date.parse("2026-07-15T09:00:00Z")
    );

    // DST spring-forward non-existent wall times return NaN consistently across timezones
    assert.ok(Number.isNaN(zonedDateTimeToEpochMs("2026-03-29T03:30", "Europe/Tallinn")));
    assert.ok(Number.isNaN(zonedDateTimeToEpochMs("2026-03-08T02:30", "America/New_York")));
    // Valid instants adjacent to spring-forward and during fall-back resolve cleanly
    assert.equal(
      zonedDateTimeToEpochMs("2026-03-29T02:59", "Europe/Tallinn"),
      Date.parse("2026-03-29T00:59:00Z")
    );
    assert.equal(
      zonedDateTimeToEpochMs("2026-03-29T04:00", "Europe/Tallinn"),
      Date.parse("2026-03-29T01:00:00Z")
    );
    assert.equal(
      zonedDateTimeToEpochMs("2026-03-08T03:30", "America/New_York"),
      Date.parse("2026-03-08T07:30:00Z")
    );
    assert.equal(
      formatDateTimeInZone(zonedDateTimeToEpochMs("2026-10-25T03:30", "Europe/Tallinn"), "Europe/Tallinn"),
      "2026-10-25T03:30"
    );

    // Invalid timezone strings normalize cleanly to null without throwing
    assert.equal(setApartmentTimeZone("Mars/Olympus_Mons"), null);
    assert.equal(getApartmentTimeZone(), null);
    assert.equal(setApartmentTimeZone("Europe/Tallinn"), "Europe/Tallinn");
    assert.equal(getApartmentTimeZone(), "Europe/Tallinn");
  });

  it("validates and refreshes Vacation Mode dates in apartment timezone regardless of browser timezone", () => {
    // 2026-12-20T12:00:30Z = 14:00:30 in Europe/Tallinn (UTC+2), 21:00:30 in Asia/Tokyo (UTC+9), 07:00:30 in New York (UTC-5)
    const now = new Date("2026-12-20T12:00:30Z");
    setApartmentTimeZone("Europe/Tallinn");

    // 14:05 Tallinn time is 5 minutes in the future (even if a browser in Tokyo thinks it is already 21:00)
    const futureInTallinn = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-20T14:05",
      draftEnd: "2026-12-20T18:00",
      live: { enabled: false },
      now
    });
    assert.equal(futureInTallinn.canSave, true);
    assert.equal(futureInTallinn.isError, false);

    // 14:00 Tallinn time is already in the past (even if a browser in New York thinks it is only 07:00)
    const pastInTallinn = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-20T14:00",
      draftEnd: "2026-12-20T18:00",
      live: { enabled: false },
      now
    });
    assert.equal(pastInTallinn.canSave, false);
    assert.equal(pastInTallinn.isError, true);

    // Refreshing past dates computes now+5m / start+1h in Europe/Tallinn wall time
    const refreshedTallinn = refreshPastVacationDraftDates({
      draftStart: "2026-12-10T09:00",
      draftEnd: "2026-12-11T18:00",
      now
    });
    assert.deepEqual(refreshedTallinn, {
      draftStart: "2026-12-20T14:05",
      draftEnd: "2026-12-20T15:05"
    });

    // Across Tallinn spring-forward DST jump (2026-03-29 03:00 -> 04:00 EEST, at 01:00Z):
    // 00:57Z is 02:57 EET -> +5 min is 04:02 EEST, +65 min is 05:02 EEST (never lands in non-existent 03:xx)
    const beforeSpringForward = new Date("2026-03-29T00:57:00Z");
    assert.deepEqual(
      refreshPastVacationDraftDates({
        draftStart: "2026-03-01T09:00",
        draftEnd: "2026-03-02T09:00",
        now: beforeSpringForward,
        timeZone: "Europe/Tallinn"
      }),
      {
        draftStart: "2026-03-29T04:02",
        draftEnd: "2026-03-29T05:02"
      }
    );
  });

  it("places Timers current-time indicator using apartment weekday and clock", () => {
    // 2026-12-20T22:30:00Z = Monday 00:30 in Europe/Tallinn, Sunday 17:30 in America/New_York
    const instant = new Date("2026-12-20T22:30:00Z");
    const timers = [
      { id: 1, kind: "baos", enabled: true, hour: 7, minute: 0, daysOfWeek: ["mon"] },
      { id: 2, kind: "baos", enabled: true, hour: 22, minute: 0, daysOfWeek: ["sun"] }
    ];

    const tallinnNext = findNextTimerInGroup(timers, instant, "Europe/Tallinn");
    assert.equal(tallinnNext.nowFormatted, "00:30");
    assert.equal(tallinnNext.dayKey, "mon");
    assert.equal(tallinnNext.dayOffset, 0);
    assert.equal(tallinnNext.insertBeforeIndex, 0);

    const nyNext = findNextTimerInGroup(timers, instant, "America/New_York");
    assert.equal(nyNext.nowFormatted, "17:30");
    assert.equal(nyNext.dayKey, "sun");
    assert.equal(nyNext.dayOffset, 0);
    assert.equal(nyNext.insertBeforeIndex, 1);
  });

  it("buckets Schedule 7-day room temperature and cell bypass history in the apartment timezone", () => {
    // Now = 2026-12-20T22:30:00Z (Monday 00:30 in Europe/Tallinn, Sunday 17:30 in America/New_York)
    const nowMs = Date.parse("2026-12-20T22:30:00Z");
    const log = [
      // 2026-12-20T22:10:00Z -> Monday 00:10 in Tallinn, Sunday 17:10 in New York
      { ts: Math.floor(Date.parse("2026-12-20T22:10:00Z") / 1000), elutuba: 21.5, cellBypass: true },
      // 2026-12-20T22:20:00Z -> Monday 00:20 in Tallinn, Sunday 17:20 in New York
      { ts: Math.floor(Date.parse("2026-12-20T22:20:00Z") / 1000), elutuba: 21.6, cellBypass: false }
    ];

    // In Europe/Tallinn, both samples belong to Monday (00:10 and 00:20), not Sunday
    const tallinnMon = buildRoomTempSeries(log, "elutuba", "mon", nowMs, "Europe/Tallinn");
    assert.deepEqual(tallinnMon.points.map((p) => [p.min, p.temp]), [
      [10, 21.5],
      [20, 21.6]
    ]);
    const tallinnSun = buildRoomTempSeries(log, "elutuba", "sun", nowMs, "Europe/Tallinn");
    assert.equal(tallinnSun.points.length, 0);

    const tallinnBypass = buildCellStateSeries(log, "mon", nowMs, "Europe/Tallinn");
    assert.deepEqual(
      tallinnBypass.bypassWindows.map((w) => [w.start, w.end, w.fullRangeLabel]),
      [[10, 20, "00:10–00:20"]]
    );

    // In America/New_York, the exact same epoch samples belong to Sunday (17:10 and 17:20)
    const nySun = buildRoomTempSeries(log, "elutuba", "sun", nowMs, "America/New_York");
    assert.deepEqual(nySun.points.map((p) => [p.min, p.temp]), [
      [17 * 60 + 10, 21.5],
      [17 * 60 + 20, 21.6]
    ]);
  });
});
