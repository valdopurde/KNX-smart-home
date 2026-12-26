import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { buildSlimStateUrl, buildSseUrl, isSseActivityStale } from "../../main/resources/static/js/core/api.js";
import { applyRoomTempLogEvent, mergeStateRoomTempLog } from "../../main/resources/static/js/schedule/schedule-data.js";

describe("SSE visible-tab watchdog staleness check", () => {
  it("returns false when neither activity nor start timestamp is recorded", () => {
    assert.equal(isSseActivityStale(0, 0, 200_000), false);
  });

  it("stays fresh while 60s heartbeats or events arrive within the default 150s threshold", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 150_000), false);
    assert.equal(isSseActivityStale(90_000, 10_000, 240_000), false);
  });

  it("flags silent drops when no activity arrives beyond the default 150s threshold", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 240_001), true);
  });

  it("uses startedAtMs after reconnect so a newly started stream is not immediately re-flagged", () => {
    // Previous activity was 3 minutes ago, but reconnect just started 5s ago
    assert.equal(isSseActivityStale(10_000, 190_000, 195_000), false);
    // If the reconnected stream never opens or receives pings for > 150s, it becomes stale again
    assert.equal(isSseActivityStale(10_000, 190_000, 340_001), true);
  });

  it("respects custom staleness thresholds when provided", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 140_000, 50_000), false);
    assert.equal(isSseActivityStale(90_000, 10_000, 140_001, 50_000), true);
  });
});

describe("Cursor-based roomTempLog SSE reconnect", () => {
  it("omits cursor query params on cold load and appends bootId + tempRev on reconnect", () => {
    assert.equal(buildSseUrl("tab-1", null), "/api/events?cid=tab-1");
    assert.equal(buildSseUrl("tab-1", { bootId: "boot-a", tempRev: 0 }), "/api/events?cid=tab-1");
    assert.equal(
      buildSseUrl("tab-1", { bootId: "boot-a", tempRev: 42 }),
      "/api/events?cid=tab-1&bootId=boot-a&tempRev=42"
    );
    assert.equal(buildSlimStateUrl(null), "/api/state?slim=1");
    assert.equal(
      buildSlimStateUrl({ bootId: "boot-a", tempRev: 42 }),
      "/api/state?slim=1&bootId=boot-a&tempRev=42"
    );
  });

  it("tracks cursor across initial load, live deltas, unchanged/delta reconnects, and server restart", () => {
    const nowMs = 1_766_750_400_000;
    const t0 = 1_766_749_800;
    const t1 = 1_766_750_400;

    // 1. Cold initial snapshot with full 7-day roomTempLog
    const cold = mergeStateRoomTempLog(null, null, {
      server: { bootId: "boot-1" },
      roomTempLogRev: 10,
      roomTempLog: [{ ts: t0, elutuba: 21.5 }]
    }, [], nowMs);
    assert.deepEqual(cold.roomTempLog, [{ ts: t0, elutuba: 21.5 }]);
    assert.deepEqual(cold.cursor, { bootId: "boot-1", tempRev: 10 });

    // 2. Live SSE roomTempLogDelta advances revision and merges sample
    const live = applyRoomTempLogEvent(cold.roomTempLog, cold.cursor, {
      sample: { ts: t1, elutuba: 21.8 },
      rev: 11
    }, nowMs);
    assert.equal(live.roomTempLog.length, 2);
    assert.deepEqual(live.cursor, { bootId: "boot-1", tempRev: 11 });

    // 3. Reconnect with 0 changed buckets omits roomTempLog & roomTempLogDelta
    const unchanged = mergeStateRoomTempLog(live.roomTempLog, live.cursor, {
      server: { bootId: "boot-1" },
      roomTempLogRev: 11
    }, [], nowMs);
    assert.equal(unchanged.roomTempLog.length, 2);
    assert.deepEqual(unchanged.cursor, { bootId: "boot-1", tempRev: 11 });

    // 4. Reconnect with missed bucket delta merges in-place and advances revision
    const deltaReconnect = mergeStateRoomTempLog(unchanged.roomTempLog, unchanged.cursor, {
      server: { bootId: "boot-1" },
      roomTempLogRev: 12,
      roomTempLogDelta: [{ ts: t1, elutuba: 22.1, co2Ppm: 680 }]
    }, [], nowMs);
    assert.equal(deltaReconnect.roomTempLog.length, 2);
    assert.equal(deltaReconnect.roomTempLog[1].elutuba, 22.1);
    assert.equal(deltaReconnect.roomTempLog[1].co2Ppm, 680);
    assert.deepEqual(deltaReconnect.cursor, { bootId: "boot-1", tempRev: 12 });

    // 5. Server restart sends new bootId + full roomTempLog replacement
    const restarted = mergeStateRoomTempLog(deltaReconnect.roomTempLog, deltaReconnect.cursor, {
      server: { bootId: "boot-2" },
      roomTempLogRev: 3,
      roomTempLog: [{ ts: t1, elutuba: 22.0 }]
    }, [], nowMs);
    assert.deepEqual(restarted.roomTempLog, [{ ts: t1, elutuba: 22.0 }]);
    assert.deepEqual(restarted.cursor, { bootId: "boot-2", tempRev: 3 });
  });
});
