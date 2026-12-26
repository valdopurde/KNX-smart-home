import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { createStore } from "../../main/resources/static/js/core/store.js";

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
});
