import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  buildSlimStateUrl,
  buildSseUrl,
  HEALTH_PING_TIMEOUT_MS,
  isSseActivityStale,
  mergeStatePatch,
  pingServer
} from "../../main/ts/core/api.ts";
import {
  createSseLifecycle,
  SSE_CONNECT_TIMEOUT_MS,
  SSE_HEALTH_PROBE_QUIET_MS
} from "../../main/ts/core/sse-lifecycle.ts";
import { applyRoomTempLogEvent, mergeStateRoomTempLog } from "../../main/ts/schedule/schedule-data.ts";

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

describe("Section-level SSE statePatch merging", () => {
  const baseState = {
    mode: "live",
    timestamp: "2026-12-26T12:00:00Z",
    server: { bootId: "b1", clients: 1, timeZone: "Europe/Tallinn" },
    apartment: { anyHeating: false },
    rooms: [{ id: "elutuba", heating: false, setpoint: 21.5 }],
    timers: [{ id: 1, description: "Morning" }],
    valloxTempTimers: [],
    timerTargets: [{ roomId: "elutuba" }],
    connections: {
      baosRest: { connected: true },
      knxTunnel: { connected: true },
      vallox: { connected: true, fanSpeedPct: 45 },
      shelly: { connected: true },
      co2: { connected: true, co2Ppm: 550 }
    },
    roomTempLog: [{ ts: 1_766_750_400, elutuba: 21.5 }]
  };

  it("merges a rooms patch without disturbing timers, connections, server, or roomTempLog", () => {
    const { state: next, changed } = mergeStatePatch(baseState, {
      timestamp: "2026-12-26T12:01:00Z",
      rooms: [{ id: "elutuba", heating: true, setpoint: 21.5 }]
    });
    assert.equal(next.timestamp, "2026-12-26T12:01:00Z");
    assert.equal(next.rooms[0].heating, true);
    assert.strictEqual(next.timers, baseState.timers);
    assert.strictEqual(next.connections, baseState.connections);
    assert.strictEqual(next.server, baseState.server);
    assert.strictEqual(next.roomTempLog, baseState.roomTempLog);
    assert.equal(changed.rooms, true);
    assert.equal(changed.timers, false);
    assert.equal(changed.connections, false);
    assert.equal(changed.server, false);
    assert.equal(changed.apartment, false);
  });

  it("merges partial connections.co2 without clobbering sibling connections", () => {
    const { state: next, changed } = mergeStatePatch(baseState, {
      timestamp: "2026-12-26T12:02:00Z",
      connections: { co2: { connected: true, co2Ppm: 720 } }
    });
    assert.equal(next.connections.co2.co2Ppm, 720);
    assert.strictEqual(next.connections.vallox, baseState.connections.vallox);
    assert.strictEqual(next.connections.baosRest, baseState.connections.baosRest);
    assert.strictEqual(next.connections.knxTunnel, baseState.connections.knxTunnel);
    assert.strictEqual(next.connections.shelly, baseState.connections.shelly);
    assert.equal(changed.connections, true);
    assert.equal(changed.connCo2, true);
    assert.equal(changed.connVallox, false);
    assert.equal(changed.connKnx, false);
  });

  it("merges timers bundle patch and sets changed.timers only", () => {
    const { state: next, changed } = mergeStatePatch(baseState, {
      timestamp: "2026-12-26T12:03:00Z",
      timers: [{ id: 1, description: "Morning" }, { id: 2, description: "Night" }],
      valloxTempTimers: [{ id: 10 }],
      timerTargets: baseState.timerTargets
    });
    assert.equal(next.timers.length, 2);
    assert.equal(next.valloxTempTimers.length, 1);
    assert.equal(changed.timers, true);
    assert.equal(changed.rooms, false);
    assert.equal(changed.server, false);
  });
});

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function createMockEventTarget() {
  const listeners = new Map();
  return {
    addEventListener(type, fn) {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(fn);
    },
    removeEventListener(type, fn) {
      listeners.get(type)?.delete(fn);
    },
    dispatch(type, event = {}) {
      for (const fn of [...(listeners.get(type) || [])]) {
        fn(event);
      }
    }
  };
}

function withMockBrowserEnv({ connectionType = "wifi", onLine = true } = {}, fn) {
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevNav = globalThis.navigator;
  const prevEventSource = globalThis.EventSource;

  const docTarget = createMockEventTarget();
  const winTarget = createMockEventTarget();
  const connTarget = createMockEventTarget();
  const conn = {
    type: connectionType,
    addEventListener: connTarget.addEventListener,
    removeEventListener: connTarget.removeEventListener,
    dispatchChange() {
      connTarget.dispatch("change");
    }
  };

  globalThis.document = {
    visibilityState: "visible",
    addEventListener: docTarget.addEventListener,
    removeEventListener: docTarget.removeEventListener,
    dispatchVisibility(state) {
      this.visibilityState = state;
      docTarget.dispatch("visibilitychange");
    }
  };
  globalThis.window = {
    addEventListener: winTarget.addEventListener,
    removeEventListener: winTarget.removeEventListener,
    dispatch: winTarget.dispatch
  };
  const nav = {
    onLine,
    connection: conn,
    sendBeacon: () => true
  };
  Object.defineProperty(globalThis, "navigator", {
    configurable: true,
    value: nav
  });
  globalThis.EventSource = { CONNECTING: 0, OPEN: 1, CLOSED: 2 };

  return Promise.resolve()
    .then(() => fn({ doc: globalThis.document, win: globalThis.window, conn, nav }))
    .finally(() => {
      globalThis.document = prevDoc;
      globalThis.window = prevWin;
      Object.defineProperty(globalThis, "navigator", { configurable: true, value: prevNav });
      globalThis.EventSource = prevEventSource;
    });
}

describe("Server health ping timeout", () => {
  it("uses a 1-second default timeout for both health ping and SSE connect", () => {
    assert.equal(HEALTH_PING_TIMEOUT_MS, 1_000);
    assert.equal(SSE_CONNECT_TIMEOUT_MS, 1_000);
  });

  it("returns true when /api/health succeeds and false on error or timeout", async () => {
    const prevFetch = globalThis.fetch;
    try {
      let capturedUrl = null;
      let capturedOpts = null;
      globalThis.fetch = async (url, opts) => {
        capturedUrl = url;
        capturedOpts = opts;
        return { ok: true };
      };
      assert.equal(await pingServer(50), true);
      assert.equal(capturedUrl, "/api/health");
      assert.equal(capturedOpts.cache, "no-store");
      assert.ok(capturedOpts.signal);

      globalThis.fetch = async () => ({ ok: false, status: 503 });
      assert.equal(await pingServer(50), false);

      // Simulate blackholed server IP on outside network where fetch never answers until aborted
      globalThis.fetch = (_url, opts) => new Promise((_resolve, reject) => {
        opts.signal.addEventListener("abort", () => reject(opts.signal.reason || new Error("Aborted")), { once: true });
      });
      const started = Date.now();
      assert.equal(await pingServer(40), false);
      const elapsed = Date.now() - started;
      assert.ok(elapsed >= 30 && elapsed < 500, `Expected ~40ms abort timeout, got ${elapsed}ms`);
    } finally {
      globalThis.fetch = prevFetch;
    }
  });
});

describe("SSE outside-network connect timeout and reachability lifecycle", () => {
  it("marks connection lost after connect timeout when EventSource hangs, then recovers if onOpen arrives later", async () => {
    await withMockBrowserEnv({}, async () => {
      const connections = [];
      const lostChanges = [];
      let state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        onConnectionChange: (lost) => lostChanges.push(lost),
        connectTimeoutMs: 40,
        watchdogCheckMs: 60_000,
        pingServerFn: async () => true,
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        assert.equal(sse.isLost(), false);
        assert.equal(connections.length, 1);

        // Server IP never answers -> connect timeout flips lost to true
        await sleep(70);
        assert.equal(sse.isLost(), true);
        assert.deepEqual(lostChanges, [true]);

        // If server later responds (e.g. slow LAN), onOpen clears lost state
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        assert.equal(sse.isLost(), false);
        assert.deepEqual(lostChanges, [true, false]);
      } finally {
        sse.destroy();
      }
    });
  });

  it("marks connection lost after connect timeout when resuming from background on an outside network", async () => {
    await withMockBrowserEnv({}, async ({ doc }) => {
      const connections = [];
      const lostChanges = [];
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        onConnectionChange: (lost) => lostChanges.push(lost),
        connectTimeoutMs: 40,
        watchdogCheckMs: 60_000,
        pingServerFn: async () => true,
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        // Connected cleanly at home before leaving
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        connections[0].opts.onState(state);
        assert.equal(sse.isLost(), false);
        lostChanges.length = 0;

        // App backgrounded at home
        doc.dispatchVisibility("hidden");
        assert.equal(connections[0].es.closed, true);
        assert.equal(sse.isLost(), false);

        // App reopened on outside network where server IP never answers
        doc.dispatchVisibility("visible");
        assert.equal(connections.length, 2);
        assert.equal(sse.isLost(), false);

        await sleep(70);
        assert.equal(sse.isLost(), true);
        assert.deepEqual(lostChanges, [true]);
      } finally {
        sse.destroy();
      }
    });
  });

  it("handles offline, online, and navigator.connection type switches promptly", async () => {
    await withMockBrowserEnv({ connectionType: "wifi" }, async ({ win, conn }) => {
      const connections = [];
      const lostChanges = [];
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        onConnectionChange: (lost) => lostChanges.push(lost),
        connectTimeoutMs: 40,
        watchdogCheckMs: 60_000,
        pingServerFn: async () => true,
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        connections[0].opts.onState(state);
        lostChanges.length = 0;

        // Noisy connection change with unchanged type should NOT reconnect
        conn.dispatchChange();
        assert.equal(connections.length, 1);

        // Switching wifi -> cellular while tab is open forces reconnect + 1s timeout
        conn.type = "cellular";
        conn.dispatchChange();
        assert.equal(connections.length, 2);
        await sleep(70);
        assert.equal(sse.isLost(), true);
        assert.deepEqual(lostChanges, [true]);

        // Recover when returning to home wifi
        conn.type = "wifi";
        conn.dispatchChange();
        assert.equal(connections.length, 3);
        connections[2].es.readyState = 1;
        connections[2].opts.onOpen();
        assert.equal(sse.isLost(), false);

        // Browser offline event immediately marks lost
        lostChanges.length = 0;
        win.dispatch("offline");
        assert.equal(sse.isLost(), true);
        assert.deepEqual(lostChanges, [true]);
        assert.equal(connections[2].es.closed, true);

        // Online event on outside network retries and stays lost after timeout
        win.dispatch("online");
        assert.equal(connections.length, 4);
        await sleep(70);
        assert.equal(sse.isLost(), true);
      } finally {
        sse.destroy();
      }
    });
  });

  it("watchdog probes server health on half-open sockets and recycles timed-out connections", async () => {
    await withMockBrowserEnv({}, async () => {
      const connections = [];
      const pingTimeouts = [];
      let pingResult = false;
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        connectTimeoutMs: 35,
        watchdogCheckMs: 55,
        healthProbeQuietMs: 30,
        pingServerFn: async (timeoutMs) => {
          pingTimeouts.push(timeoutMs);
          return pingResult;
        },
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        // Open initially, then simulate silent drop (readyState still OPEN, no browser network event)
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        connections[0].opts.onState(state);
        assert.equal(sse.isLost(), false);

        // First watchdog tick runs health ping (which returns false) -> marks lost and restarts SSE
        await sleep(80);
        assert.ok(pingTimeouts.length >= 1);
        assert.equal(pingTimeouts[0], 35);
        assert.equal(sse.isLost(), true);
        assert.ok(connections.length >= 2);
        assert.equal(connections[0].es.closed, true);

        // Next watchdog tick recycles the timed-out CONNECTING socket so returning home can recover
        const countAfterDrop = connections.length;
        await sleep(80);
        assert.ok(connections.length > countAfterDrop);
      } finally {
        sse.destroy();
      }
    });
  });

  it("skips watchdog /api/health probe while SSE activity is recent and probes once quiet window elapses", async () => {
    assert.equal(SSE_HEALTH_PROBE_QUIET_MS, 65_000);
    await withMockBrowserEnv({}, async () => {
      const connections = [];
      let pingCalls = 0;
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        connectTimeoutMs: 40,
        watchdogCheckMs: 35,
        healthProbeQuietMs: 90,
        pingServerFn: async () => {
          pingCalls++;
          return true;
        },
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        connections[0].opts.onState(state);

        // Keep SSE active with a ping before healthProbeQuietMs -> watchdog must NOT call /api/health
        await sleep(50);
        connections[0].opts.onPing();
        await sleep(50);
        assert.equal(pingCalls, 0, "Watchdog must skip /api/health while SSE received recent events/pings");

        // Once quiet past healthProbeQuietMs (90ms), watchdog runs the reachability probe
        await sleep(110);
        assert.ok(pingCalls >= 1, "Watchdog must probe /api/health after SSE stays quiet past quiet window");
      } finally {
        sse.destroy();
      }
    });
  });

  it("checkConnection probes health immediately and marks lost when unreachable or reconnects when lost", async () => {
    await withMockBrowserEnv({}, async () => {
      const connections = [];
      let pingResult = false;
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        connectTimeoutMs: 40,
        watchdogCheckMs: 60_000,
        pingServerFn: async () => pingResult,
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        assert.equal(sse.isLost(), false);

        // Manual check while half-open on outside network -> turns lost immediately after ping fails
        assert.equal(await sse.checkConnection(), false);
        assert.equal(sse.isLost(), true);
        assert.equal(connections.length, 2);

        // Manual check while already lost -> immediately retries SSE so returning home recovers
        await sse.checkConnection();
        assert.equal(connections.length, 3);
        connections[2].es.readyState = 1;
        connections[2].opts.onOpen();
        assert.equal(sse.isLost(), false);
      } finally {
        sse.destroy();
      }
    });
  });

  it("closes EventSource on onError and schedules a fresh reconnect with updated cursor and backoff", async () => {
    await withMockBrowserEnv({}, async () => {
      const connections = [];
      let cursor = null;
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        getRoomTempLogCursor: () => cursor,
        connectTimeoutMs: 500,
        watchdogCheckMs: 60_000,
        reconnectBaseDelayMs: 30,
        reconnectMaxDelayMs: 120,
        pingServerFn: async () => true,
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        assert.equal(connections.length, 1);
        assert.equal(connections[0].opts.roomTempLogCursor, null);

        // Initial snapshot + live delta advance cursor before transient Wi-Fi drop
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        connections[0].opts.onState(state);
        cursor = { bootId: "boot-1", tempRev: 42 };

        // Transient error must close old EventSource immediately and NOT reconnect synchronously
        connections[0].opts.onError();
        assert.equal(connections[0].es.closed, true, "onError must close EventSource to prevent stale native reconnect");
        assert.equal(sse.isLost(), true);
        assert.equal(connections.length, 1);

        // After base backoff (~30ms), reconnect opens fresh EventSource with updated cursor & new cid
        await sleep(55);
        assert.equal(connections.length, 2);
        assert.deepEqual(connections[1].opts.roomTempLogCursor, { bootId: "boot-1", tempRev: 42 });
        assert.notEqual(connections[1].opts.clientId, connections[0].opts.clientId);

        // Second consecutive error backs off to 2x base (~60ms)
        connections[1].opts.onError();
        assert.equal(connections[1].es.closed, true);
        await sleep(25);
        assert.equal(connections.length, 2, "Second retry must respect doubled backoff delay");
        await sleep(60);
        assert.equal(connections.length, 3);

        // Successful open resets backoff back to base (~30ms)
        connections[2].es.readyState = 1;
        connections[2].opts.onOpen();
        assert.equal(sse.isLost(), false);
        cursor = { bootId: "boot-1", tempRev: 55 };
        connections[2].opts.onError();
        await sleep(50);
        assert.equal(connections.length, 4);
        assert.deepEqual(connections[3].opts.roomTempLogCursor, { bootId: "boot-1", tempRev: 55 });
      } finally {
        sse.destroy();
      }
    });
  });

  it("skips watchdog restarts and error backoff retries while browser is offline, then resumes on online", async () => {
    await withMockBrowserEnv({ onLine: true }, async ({ win, nav }) => {
      const connections = [];
      let pingCalls = 0;
      let cursor = { bootId: "boot-1", tempRev: 10 };
      const state = { connections: { baosRest: { connected: true } } };

      const sse = createSseLifecycle({
        getState: () => state,
        getRoomTempLogCursor: () => cursor,
        connectTimeoutMs: 40,
        watchdogCheckMs: 30,
        reconnectBaseDelayMs: 20,
        reconnectMaxDelayMs: 80,
        pingServerFn: async () => {
          pingCalls++;
          return false;
        },
        connectSseFn: (opts) => {
          const es = { readyState: 0, closed: false, close() { this.closed = true; this.readyState = 2; } };
          connections.push({ opts, es });
          return es;
        }
      });

      try {
        sse.start();
        connections[0].es.readyState = 1;
        connections[0].opts.onOpen();
        connections[0].opts.onState(state);
        assert.equal(connections.length, 1);

        // Browser goes offline -> closes EventSource, marks lost, and watchdog must NOT restart it
        nav.onLine = false;
        win.dispatch("offline");
        assert.equal(connections[0].es.closed, true);
        assert.equal(sse.isLost(), true);

        await sleep(110);
        assert.equal(connections.length, 1, "Watchdog must not restart SSE while navigator.onLine is false");
        assert.equal(pingCalls, 0, "Watchdog must not probe health while offline");

        // Browser comes back online -> immediately opens fresh SSE with current cursor
        nav.onLine = true;
        cursor = { bootId: "boot-1", tempRev: 15 };
        win.dispatch("online");
        assert.equal(connections.length, 2);
        assert.deepEqual(connections[1].opts.roomTempLogCursor, { bootId: "boot-1", tempRev: 15 });
      } finally {
        sse.destroy();
      }
    });
  });
});
