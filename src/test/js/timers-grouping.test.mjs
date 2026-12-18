import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import { buildRoomColorMap, resolveRoomColor, ROOM_SLOT_COUNT } from "../../main/resources/static/js/core/dom.js";
import { findNextTimerInGroup, getTimerRoomInfo, groupTimersByRoom, TIMER_KINDS } from "../../main/resources/static/js/timers/timer-kinds.js";

describe("shared KNX room color mapping and timers grouping", () => {
  it("derives identical room colors for chart and timers from KNX rooms and timerTargets order", () => {
    const rooms = [
      { id: "room-a", name: "Room A" },
      { id: "room-b", name: "Room B" },
      { id: "room-c", name: "Room C" }
    ];
    const timerTargets = [
      { roomId: "room-a", name: "Room A" },
      { roomId: "room-b", name: "Room B" },
      { roomId: "room-c", name: "Room C" },
      { roomId: "whole-home", name: "Whole Home" }
    ];

    const chartMap = buildRoomColorMap(rooms);
    const timersMap = buildRoomColorMap(rooms, timerTargets);

    for (let i = 0; i < rooms.length; i++) {
      assert.deepEqual(
        resolveRoomColor(rooms[i].id, chartMap),
        resolveRoomColor(rooms[i].id, timersMap)
      );
      assert.equal(resolveRoomColor(rooms[i].id, timersMap).colorClass, `timer-room-slot-${i}`);
      assert.equal(resolveRoomColor(rooms[i].id, timersMap).color, `var(--room-slot-${i})`);
    }
    assert.equal(resolveRoomColor("whole-home", timersMap).colorClass, "timer-room-slot-3");
    assert.equal(resolveRoomColor("whole-home", timersMap).color, "var(--room-slot-3)");
  });

  it("wraps slots cleanly when KNX has more rooms than palette slots", () => {
    const rooms = Array.from({ length: ROOM_SLOT_COUNT + 2 }, (_, i) => ({ id: `r${i}` }));
    const map = buildRoomColorMap(rooms);
    assert.equal(resolveRoomColor("r0", map).slot, 0);
    assert.equal(resolveRoomColor(`r${ROOM_SLOT_COUNT}`, map).slot, 0);
    assert.equal(resolveRoomColor(`r${ROOM_SLOT_COUNT + 1}`, map).slot, 1);
  });

  it("falls back to Other for unmapped BAOS datapoints without a room", () => {
    const map = buildRoomColorMap([{ id: "kitchen" }]);
    assert.deepEqual(
      getTimerRoomInfo({ kind: "baos", roomId: null, roomName: null, targetLabel: "DP 99" }, map),
      {
        key: "other",
        roomId: null,
        roomName: null,
        displayName: "Other",
        color: "var(--room-other)",
        colorClass: "timer-room-other"
      }
    );
  });

  it("groups timers by room in first-seen order, consolidates BAOS and App targets, and assigns slots dynamically to extra rooms", () => {
    const rooms = [
      { id: "bath", name: "Bath" },
      { id: "living", name: "Living" }
    ];
    const timerTargets = [
      { roomId: "bath", name: "Bath" },
      { roomId: "living", name: "Living" },
      { roomId: "home", name: "Home" }
    ];
    const roomColorMap = buildRoomColorMap(rooms, timerTargets);

    const timers = [
      { id: 1, kind: "baos", roomId: "living", roomName: "Living", targetLabel: "Temperature Setpoint" },
      { id: 2, kind: "baos", roomId: "living", roomName: "Living", targetLabel: "Temperature Setpoint" },
      { id: 3, kind: "baos", roomId: "home", roomName: "Home", targetLabel: "All Rooms (Away / Home)" },
      { id: 4, kind: "baos", roomId: "bath", roomName: "Bath", targetLabel: "Temperature Setpoint" },
      { id: 5, kind: "cooling", roomId: "home", roomName: "Home", targetLabel: "Cooling" },
      { id: 6, kind: "valloxTemp", roomId: "home", roomName: "Home", targetLabel: "Vallox Target Temp" },
      { id: 7, kind: "baos", roomId: "sauna", roomName: "Sauna", targetLabel: "Temperature Setpoint" }
    ];

    const groups = groupTimersByRoom(timers, roomColorMap);
    assert.deepEqual(
      groups.map((g) => ({ key: g.key, displayName: g.displayName, colorClass: g.colorClass, ids: g.timers.map((t) => t.id) })),
      [
        { key: "living", displayName: "Living", colorClass: "timer-room-slot-1", ids: [1, 2] },
        { key: "home", displayName: "Home", colorClass: "timer-room-slot-2", ids: [3, 5, 6] },
        { key: "bath", displayName: "Bath", colorClass: "timer-room-slot-0", ids: [4] },
        { key: "sauna", displayName: "Sauna", colorClass: "timer-room-slot-3", ids: [7] }
      ]
    );
  });

  it("formats target labels without repeating the room prefix", () => {
    assert.equal(TIMER_KINDS.baos.formatTargetLabel({ roomName: "Bath", targetLabel: "Temperature Setpoint" }), "Temperature Setpoint");
    assert.equal(TIMER_KINDS.baos.formatTargetLabel({}), "—");
    assert.equal(TIMER_KINDS.cooling.formatTargetLabel({}), "Cooling");
    assert.equal(TIMER_KINDS.valloxTemp.formatTargetLabel({}), "Vallox Target Temp");
  });

  it("sorts timers chronologically within each room group across BAOS and App kinds", () => {
    const timers = [
      { id: 1, kind: "baos", roomId: "apartment", roomName: "Korter", hour: 18, minute: 0, second: 10 },
      { id: 2, kind: "cooling", roomId: "apartment", roomName: "Korter", hour: 12, minute: 30, second: 0 },
      { id: 3, kind: "valloxTemp", roomId: "apartment", roomName: "Korter", hour: 6, minute: 15, second: 0 },
      { id: 4, kind: "baos", roomId: "apartment", roomName: "Korter", hour: 18, minute: 0, second: 5 },
      { id: 5, kind: "baos", roomId: "apartment", roomName: "Korter" }
    ];
    const [group] = groupTimersByRoom(timers);
    assert.deepEqual(group.timers.map((t) => t.id), [3, 2, 4, 1, 5]);
  });
});

describe("timers current-time indicator placement", () => {
  const ALL = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];
  const WEEKDAYS = ["mon", "tue", "wed", "thu", "fri"];
  const WEEKENDS = ["sat", "sun"];

  // 2026-12-07 is a Monday; 2026-12-11 is Friday; 2026-12-12 is Saturday; 2026-12-13 is Sunday
  const localDate = (dayOfMonth, hour, minute) => new Date(2026, 11, dayOfMonth, hour, minute, 0);

  it("places indicator between last-fired and next timer during the day (3 pm example)", () => {
    const timers = [
      { id: 1, enabled: true, hour: 7, minute: 0, timeFormatted: "07:00", daysOfWeek: ALL },
      { id: 2, enabled: true, hour: 14, minute: 0, timeFormatted: "14:00", daysOfWeek: ALL },
      { id: 3, enabled: true, hour: 22, minute: 0, timeFormatted: "22:00", daysOfWeek: ALL }
    ];
    const next = findNextTimerInGroup(timers, localDate(7, 15, 0));
    assert.deepEqual(next, {
      insertBeforeIndex: 2,
      nextIndices: [2],
      dayOffset: 0,
      dayKey: "mon",
      nowMinutes: 15 * 60,
      nowFormatted: "15:00",
      nextTimeFormatted: "22:00",
      nextDayLabel: null
    });
  });

  it("places indicator before the first timer at 2 am and when later than the last timer", () => {
    const timers = [
      { id: 1, enabled: true, hour: 7, minute: 0, timeFormatted: "07:00", daysOfWeek: ALL },
      { id: 2, enabled: true, hour: 22, minute: 0, timeFormatted: "22:00", daysOfWeek: ALL }
    ];

    const at2am = findNextTimerInGroup(timers, localDate(7, 2, 0));
    assert.equal(at2am.insertBeforeIndex, 0);
    assert.equal(at2am.dayOffset, 0);
    assert.equal(at2am.nextDayLabel, null);
    assert.equal(at2am.nowFormatted, "02:00");

    const at2330 = findNextTimerInGroup(timers, localDate(7, 23, 30));
    assert.equal(at2330.insertBeforeIndex, 0);
    assert.equal(at2330.dayOffset, 1);
    assert.equal(at2330.dayKey, "tue");
    assert.equal(at2330.nextDayLabel, "Tomorrow");
    assert.equal(at2330.nowFormatted, "23:30");
  });

  it("advances past a timer on its exact trigger minute", () => {
    const timers = [
      { id: 1, enabled: true, hour: 7, minute: 0, daysOfWeek: ALL },
      { id: 2, enabled: true, hour: 22, minute: 0, daysOfWeek: ALL }
    ];
    assert.equal(findNextTimerInGroup(timers, localDate(7, 6, 59)).insertBeforeIndex, 0);
    assert.equal(findNextTimerInGroup(timers, localDate(7, 7, 0)).insertBeforeIndex, 1);
    assert.equal(findNextTimerInGroup(timers, localDate(7, 22, 0)).insertBeforeIndex, 0);
    assert.equal(findNextTimerInGroup(timers, localDate(7, 22, 0)).dayOffset, 1);
  });

  it("skips disabled timers and returns null when all timers in a group are disabled", () => {
    const timers = [
      { id: 1, enabled: true, hour: 7, minute: 0, daysOfWeek: ALL },
      { id: 2, enabled: false, hour: 14, minute: 0, daysOfWeek: ALL },
      { id: 3, enabled: true, hour: 22, minute: 0, daysOfWeek: ALL }
    ];
    assert.equal(findNextTimerInGroup(timers, localDate(7, 10, 0)).insertBeforeIndex, 2);

    const onlyMorningEnabled = [
      { id: 1, enabled: true, hour: 7, minute: 0, daysOfWeek: ALL },
      { id: 2, enabled: false, hour: 22, minute: 30, daysOfWeek: WEEKDAYS }
    ];
    const wrapped = findNextTimerInGroup(onlyMorningEnabled, localDate(7, 15, 0));
    assert.equal(wrapped.insertBeforeIndex, 0);
    assert.equal(wrapped.nextDayLabel, "Tomorrow");

    const allDisabled = [
      { id: 1, enabled: false, hour: 7, minute: 0, daysOfWeek: ALL },
      { id: 2, enabled: false, hour: 22, minute: 0, daysOfWeek: ALL }
    ];
    assert.equal(findNextTimerInGroup(allDisabled, localDate(7, 15, 0)), null);
  });

  it("respects weekday and weekend schedules across days and wraps a once-weekly timer at its exact minute", () => {
    const timers = [
      { id: 1, enabled: true, hour: 7, minute: 0, daysOfWeek: WEEKDAYS },
      { id: 2, enabled: true, hour: 9, minute: 0, daysOfWeek: WEEKENDS },
      { id: 3, enabled: true, hour: 22, minute: 0, daysOfWeek: ALL }
    ];

    // Monday 08:00 -> skips weekend 09:00, next is 22:00 today
    const mon8 = findNextTimerInGroup(timers, localDate(7, 8, 0));
    assert.equal(mon8.insertBeforeIndex, 2);
    assert.equal(mon8.dayOffset, 0);

    // Saturday 06:00 -> skips weekday 07:00, next is 09:00 today
    const sat6 = findNextTimerInGroup(timers, localDate(12, 6, 0));
    assert.equal(sat6.insertBeforeIndex, 1);
    assert.equal(sat6.dayOffset, 0);

    // Friday 23:00 -> next is Saturday 09:00 (Tomorrow)
    const fri23 = findNextTimerInGroup(timers, localDate(11, 23, 0));
    assert.equal(fri23.insertBeforeIndex, 1);
    assert.equal(fri23.dayOffset, 1);
    assert.equal(fri23.nextDayLabel, "Tomorrow");

    // Saturday 15:00 with weekday-only timers -> next is Monday 07:00
    const weekdaysOnly = [
      { id: 1, enabled: true, hour: 7, minute: 0, daysOfWeek: WEEKDAYS },
      { id: 2, enabled: true, hour: 22, minute: 0, daysOfWeek: WEEKDAYS }
    ];
    const sat15 = findNextTimerInGroup(weekdaysOnly, localDate(12, 15, 0));
    assert.equal(sat15.insertBeforeIndex, 0);
    assert.equal(sat15.dayOffset, 2);
    assert.equal(sat15.nextDayLabel, "Mon");

    // Single Monday-only timer at its exact minute -> wraps 7 days to next Mon
    const monOnly = [{ id: 1, enabled: true, hour: 15, minute: 0, daysOfWeek: ["mon"] }];
    const monExact = findNextTimerInGroup(monOnly, localDate(7, 15, 0));
    assert.equal(monExact.insertBeforeIndex, 0);
    assert.equal(monExact.dayOffset, 7);
    assert.equal(monExact.nextDayLabel, "Mon");
  });

  it("highlights all simultaneous timers firing at the exact same next minute", () => {
    const timers = [
      { id: 1, kind: "baos", enabled: true, hour: 7, minute: 0, second: 5, daysOfWeek: ALL },
      { id: 2, kind: "valloxTemp", enabled: true, hour: 7, minute: 0, second: 0, daysOfWeek: ALL },
      { id: 3, kind: "cooling", enabled: true, hour: 18, minute: 0, second: 0, daysOfWeek: ALL }
    ];
    const next = findNextTimerInGroup(timers, localDate(7, 6, 30));
    assert.equal(next.insertBeforeIndex, 0);
    assert.deepEqual(next.nextIndices, [0, 1]);
  });
});

describe("renderTimers DOM indicator rows", () => {
  const prevDocument = globalThis.document;

  function makeClassList(initial = "") {
    const set = new Set(String(initial).split(/\s+/).filter(Boolean));
    return {
      add(...cls) { cls.forEach((c) => set.add(c)); },
      remove(...cls) { cls.forEach((c) => set.delete(c)); },
      contains(c) { return set.has(c); },
      toString() { return [...set].join(" "); }
    };
  }

  function makeFakeNode(tagName) {
    let classList = makeClassList();
    const children = [];
    const node = {
      tagName: tagName.toUpperCase(),
      dataset: {},
      children,
      _innerHTML: "",
      get classList() { return classList; },
      get className() { return classList.toString(); },
      set className(val) { classList = makeClassList(val); },
      get innerHTML() { return node._innerHTML; },
      set innerHTML(val) {
        node._innerHTML = String(val);
        if (val === "") children.length = 0;
      },
      appendChild(child) {
        children.push(child);
        return child;
      },
      querySelector() {
        return { addEventListener() {} };
      }
    };
    return node;
  }

  after(() => {
    if (prevDocument === undefined) delete globalThis.document;
    else globalThis.document = prevDocument;
  });

  it("renders a current-time row per active room group and updates when time advances", async () => {
    const tbody = makeFakeNode("tbody");
    globalThis.document = {
      getElementById: (id) => (id === "timers-table-body" ? tbody : null),
      createElement: (tag) => makeFakeNode(tag)
    };

    const { invalidateTimersView, renderTimers } = await import("../../main/resources/static/js/timers/timers.js");
    invalidateTimersView();

    const rooms = [
      { id: "vannituba", name: "Vannituba" },
      { id: "elutuba", name: "Elutuba" },
      { id: "magamistuba", name: "Magamistuba" }
    ];
    const ALL = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];
    const baosTimers = [
      { id: 1, description: "Bath Morning", enabled: true, roomId: "vannituba", roomName: "Vannituba", targetLabel: "Temperature Setpoint", hour: 7, minute: 0, timeFormatted: "07:00", daysOfWeek: ALL },
      { id: 2, description: "Bath Night", enabled: true, roomId: "vannituba", roomName: "Vannituba", targetLabel: "Temperature Setpoint", hour: 23, minute: 0, timeFormatted: "23:00", daysOfWeek: ALL },
      { id: 3, description: "Living Morning", enabled: true, roomId: "elutuba", roomName: "Elutuba", targetLabel: "Temperature Setpoint", hour: 7, minute: 0, timeFormatted: "07:00", daysOfWeek: ALL },
      { id: 4, description: "Living Night", enabled: false, roomId: "elutuba", roomName: "Elutuba", targetLabel: "Temperature Setpoint", hour: 22, minute: 30, timeFormatted: "22:30", daysOfWeek: ALL },
      { id: 5, description: "Bed Off", enabled: false, roomId: "magamistuba", roomName: "Magamistuba", targetLabel: "Temperature Setpoint", hour: 8, minute: 0, timeFormatted: "08:00", daysOfWeek: ALL }
    ];

    // 15:00 on Monday:
    // - Vannituba: between 07:00 and 23:00
    // - Elutuba: before 07:00 (since 22:30 is disabled, 07:00 Tomorrow is next)
    // - Magamistuba: no indicator (all disabled)
    renderTimers(baosTimers, [], [], rooms, [], new Date(2026, 11, 7, 15, 0, 0));

    const summary = tbody.children.map((tr) => ({
      room: tr.dataset.roomKey,
      isGroup: tr.classList.contains("timer-group-row"),
      isNow: tr.classList.contains("timer-now-row"),
      isBeforeNow: tr.classList.contains("timer-row-before-now"),
      isNext: tr.classList.contains("timer-row-next"),
      html: tr.innerHTML
    }));

    const bathRows = summary.filter((r) => r.room === "vannituba");
    assert.deepEqual(
      bathRows.map((r) => (r.isGroup ? "group" : r.isNow ? "now" : r.isBeforeNow ? "before-now" : r.isNext ? "next" : "row")),
      ["group", "before-now", "now", "next"]
    );
    assert.match(bathRows[2].html, /15:00/);
    assert.match(bathRows[2].html, />Next /);

    const livingRows = summary.filter((r) => r.room === "elutuba");
    assert.deepEqual(
      livingRows.map((r) => (r.isGroup ? "group" : r.isNow ? "now" : r.isNext ? "next" : "row")),
      ["group", "now", "next", "row"]
    );
    assert.match(livingRows[1].html, /15:00/);
    assert.match(livingRows[1].html, /Next Tomorrow/);

    const bedRows = summary.filter((r) => r.room === "magamistuba");
    assert.equal(bedRows.some((r) => r.isNow), false);

    // Advance time to 23:15 -> Vannituba indicator moves before 07:00 (Tomorrow)
    renderTimers(baosTimers, [], [], rooms, [], new Date(2026, 11, 7, 23, 15, 0));
    const bathRowsLate = tbody.children
      .filter((tr) => tr.dataset.roomKey === "vannituba")
      .map((tr) => (tr.classList.contains("timer-group-row") ? "group" : tr.classList.contains("timer-now-row") ? "now" : tr.classList.contains("timer-row-next") ? "next" : "row"));
    assert.deepEqual(bathRowsLate, ["group", "now", "next", "row"]);
    const bathNowHtml = tbody.children.find((tr) => tr.dataset.roomKey === "vannituba" && tr.classList.contains("timer-now-row")).innerHTML;
    assert.match(bathNowHtml, /23:15/);
    assert.match(bathNowHtml, /Next Tomorrow/);
  });
});
