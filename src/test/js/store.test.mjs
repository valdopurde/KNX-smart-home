import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { createStore } from "../../main/ts/core/store.ts";

describe("createStore pub/sub store", () => {
  it("notifies all subscribers on setState and tracks version", () => {
    const store = createStore();
    assert.equal(store.getState(), null);
    assert.equal(store.getVersion(), 0);

    const calls = [];
    store.subscribe(["rooms"], (s, changed) => calls.push({ sub: "rooms", rooms: s.rooms, all: changed.all }));
    store.subscribe(["apartment"], (s, changed) => calls.push({ sub: "apartment", apt: s.apartment, all: changed.all }));

    store.setState({ rooms: [{ id: "elutuba" }], apartment: { boost: false }, server: { timeZone: "Europe/Tallinn" } });
    assert.equal(store.getVersion(), 1);
    assert.deepEqual(calls, [
      { sub: "rooms", rooms: [{ id: "elutuba" }], all: true },
      { sub: "apartment", apt: { boost: false }, all: true }
    ]);
  });

  it("only notifies matching subscribers on patchState and detects timezone changes", () => {
    const store = createStore();
    store.setState({
      rooms: [{ id: "elutuba", airTemp: 21 }],
      apartment: { boost: false },
      connections: { vallox: { connected: true } },
      server: { timeZone: "Europe/Tallinn" }
    });

    const events = [];
    store.subscribe(["rooms"], () => events.push("rooms"));
    store.subscribe(["apartment"], () => events.push("apartment"));
    store.subscribe(["tz"], () => events.push("tz"));
    store.subscribe(["connections"], () => events.push("connections"));

    assert.equal(store.patchState({ rooms: [{ id: "elutuba", airTemp: 21.5 }] }), true);
    assert.deepEqual(events, ["rooms"]);

    events.length = 0;
    assert.equal(store.patchState({ server: { timeZone: "Europe/Tallinn" } }), true);
    assert.deepEqual(events, []);

    events.length = 0;
    assert.equal(store.patchState({ server: { timeZone: "UTC" } }), true);
    assert.deepEqual(events, ["tz"]);

    events.length = 0;
    assert.equal(store.patchState({ connections: { vallox: { connected: false } } }), true);
    assert.deepEqual(events, ["connections"]);
  });

  it("supports scoped slice updates, no-op skips, wildcard listeners, and unsubscribe", () => {
    const store = createStore();
    assert.equal(store.update((s) => s, ["apartment"]), false);

    store.setState({ apartment: { co2Auto: { enabled: false } }, connections: { vallox: { homeSpeedPct: 40 } } });
    const versionAfterSet = store.getVersion();

    const hits = [];
    const unsubApt = store.subscribe(["apartment"], (s) => hits.push(`apt:${s.apartment.co2Auto.enabled}`));
    const unsubAny = store.subscribe("*", (_s, changed) => hits.push(`any:${Object.keys(changed).sort().join(",")}`));

    // No-op returning same reference does not notify or bump version
    assert.equal(store.update((prev) => prev, ["apartment"]), false);
    assert.equal(store.getVersion(), versionAfterSet);
    assert.deepEqual(hits, []);

    assert.equal(
      store.update(
        (prev) => ({ ...prev, apartment: { ...prev.apartment, co2Auto: { enabled: true } } }),
        ["apartment"]
      ),
      true
    );
    assert.equal(store.getVersion(), versionAfterSet + 1);
    assert.deepEqual(hits, ["apt:true", "any:apartment"]);

    unsubApt();
    unsubAny();
    hits.length = 0;

    store.update(
      (prev) => ({ ...prev, connections: { ...prev.connections, vallox: { homeSpeedPct: 55 } } }),
      ["connVallox", "connections"]
    );
    assert.deepEqual(hits, []);
    assert.equal(store.getState().connections.vallox.homeSpeedPct, 55);
  });

  it("coalesces burst updates into a single scheduled flush with merged changed flags", () => {
    const scheduled = [];
    const store = createStore(null, {
      scheduleFlush: (fn) => scheduled.push(fn)
    });

    const events = [];
    store.subscribe(["server"], (s) => events.push(`server:${s.server.timeZone}`));
    store.subscribe(["rooms", "apartment", "roomTempLog", "tz"], (s, changed) => {
      events.push(`chart:${Object.keys(changed).filter((k) => changed[k]).sort().join(",")}:${s.rooms[0].airTemp}:${s.roomTempLog.length}`);
    });
    store.subscribe(["connections"], (s) => events.push(`conn:${s.connections.co2.co2Ppm}`));

    store.setState({
      rooms: [{ id: "elutuba", airTemp: 21.0 }],
      apartment: { boost: { state: "ENABLED" } },
      connections: { vallox: { connected: true }, co2: { co2Ppm: 500 } },
      server: { timeZone: "Europe/Tallinn" },
      roomTempLog: [{ ts: 1000, elutuba: 21.0 }]
    });
    assert.equal(scheduled.length, 1);
    assert.deepEqual(events, []);
    scheduled.shift()();
    assert.equal(events.length, 3);
    events.length = 0;

    // Simulate a burst: combined statePatch + immediate roomTempLogDelta before next frame
    store.patchState({
      rooms: [{ id: "elutuba", airTemp: 21.6 }],
      apartment: { boost: { state: "RUNNING" } },
      connections: { co2: { co2Ppm: 720 } },
      server: { timeZone: "UTC" }
    });
    store.update(
      (prev) => ({ ...prev, roomTempLog: [...prev.roomTempLog, { ts: 1600, elutuba: 21.6 }] }),
      ["roomTempLog"]
    );

    // State and version are immediately readable synchronously before the frame flushes
    assert.equal(store.getState().rooms[0].airTemp, 21.6);
    assert.equal(store.getState().roomTempLog.length, 2);
    assert.equal(store.getVersion(), 3);
    assert.equal(scheduled.length, 1, "Multiple burst mutations must schedule only one flush");
    assert.deepEqual(events, [], "Subscribers must not fire until the scheduled flush runs");

    // Single flush delivers server subscriber first, then chart once with merged flags, then connections
    scheduled.shift()();
    assert.deepEqual(events, [
      "server:UTC",
      "chart:apartment,connCo2,connections,roomTempLog,rooms,server,tz:21.6:2",
      "conn:720"
    ]);

    // Empty patch with no changed keys must not schedule an unnecessary flush
    assert.equal(store.patchState({ timestamp: "2026-12-26T12:05:00Z" }), true);
    assert.equal(scheduled.length, 0);
  });
});
