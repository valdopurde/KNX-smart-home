import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { buildRoomColorMap, resolveRoomColor, ROOM_SLOT_COUNT } from "../../main/resources/static/js/ui.js";
import { getTimerRoomInfo, groupTimersByRoom, TIMER_KINDS } from "../../main/resources/static/js/timer-kinds.js";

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
});
