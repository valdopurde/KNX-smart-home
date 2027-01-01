import { describe, it, beforeEach, afterEach, after } from "node:test";
import assert from "node:assert/strict";

function createFakeEl() {
  return {
    innerHTML: "",
    textContent: "",
    addEventListener() {}
  };
}

let els = new Map();
function resetDom() {
  els = new Map([
    ["telegram-log", createFakeEl()],
    ["vallox-log", createFakeEl()],
    ["co2-log", createFakeEl()],
    ["app-log", createFakeEl()]
  ]);
}

globalThis.document = {
  visibilityState: "visible",
  getElementById(id) {
    return els.get(id) || null;
  }
};

const realFetch = globalThis.fetch;
let fetchCalls = [];
let responseQueue = [];

globalThis.fetch = async (url) => {
  fetchCalls.push(url);
  assert.ok(responseQueue.length > 0, `Unexpected fetch call to ${url}`);
  const next = responseQueue.shift();
  if (next instanceof Error) {
    throw next;
  }
  return {
    ok: true,
    status: 200,
    async json() {
      return next;
    }
  };
};

let caseId = 0;
let activeMonitor = null;

async function loadFreshBusMonitor() {
  activeMonitor = await import(`../../main/ts/views/bus-monitor.ts?case=${++caseId}`);
  return activeMonitor;
}

const mkTg = (decoded) => ({
  time: "12:00:00",
  kind: "RX",
  source: "1.1.1",
  destination: "1/1/1",
  apci: "Write",
  decoded,
  label: "Room"
});

const mkVx = (summary) => ({
  time: "12:00:00",
  kind: "RX",
  command: "READ",
  summary,
  details: ""
});

const mkCo2 = (ppm) => ({
  time: "12:00:00",
  kind: "RX",
  co2Ppm: ppm,
  tempC: 21.5,
  rhPct: 45.0,
  details: ""
});

const mkApp = (message) => ({
  time: "12:00:00",
  level: "INFO",
  logger: "app",
  message
});

describe("Bus monitor incremental polling and restart recovery", () => {
  beforeEach(() => {
    resetDom();
    fetchCalls = [];
    responseQueue = [];
    activeMonitor = null;
  });

  afterEach(() => {
    if (activeMonitor) {
      activeMonitor.setLogsTabActive(false);
    }
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("loads all four panels initially and prepends incremental deltas without wiping unchanged panels", async () => {
    const mon = await loadFreshBusMonitor();

    responseQueue.push({
      bootId: "boot-1",
      tgSeq: 10,
      vxSeq: 5,
      co2Seq: 3,
      appSeq: 20,
      telegrams: [mkTg("TG-10")],
      valloxEvents: [mkVx("VX-5")],
      co2Events: [mkCo2(610)],
      appLogs: [mkApp("APP-20")]
    });

    await mon.setLogsTabActive(true);

    assert.deepEqual(fetchCalls, ["/api/logs"]);
    assert.match(els.get("telegram-log").innerHTML, /TG-10/);
    assert.match(els.get("vallox-log").innerHTML, /VX-5/);
    assert.match(els.get("co2-log").innerHTML, /610\.0 ppm/);
    assert.match(els.get("app-log").innerHTML, /APP-20/);

    // Incremental poll returns only new telegrams; other 3 arrays are omitted by SnapshotBuilder.buildLogs
    responseQueue.push({
      bootId: "boot-1",
      tgSeq: 11,
      vxSeq: 5,
      co2Seq: 3,
      appSeq: 20,
      telegrams: [mkTg("TG-11")]
    });

    await mon.refreshLogsIfActive();

    assert.equal(fetchCalls[1], "/api/logs?tgSeq=10&vxSeq=5&co2Seq=3&appSeq=20");
    assert.match(els.get("telegram-log").innerHTML, /TG-11[\s\S]*TG-10/);
    assert.match(els.get("vallox-log").innerHTML, /VX-5/);
    assert.match(els.get("co2-log").innerHTML, /610\.0 ppm/);
    assert.match(els.get("app-log").innerHTML, /APP-20/);
  });

  it("re-fetches an un-cursored snapshot after restart so unaffected streams with equal/higher seq are not wiped", async () => {
    const mon = await loadFreshBusMonitor();

    // Pre-restart initial load
    responseQueue.push({
      bootId: "boot-1",
      tgSeq: 50,
      vxSeq: 4,
      co2Seq: 2,
      appSeq: 80,
      telegrams: [mkTg("OLD-TG")],
      valloxEvents: [mkVx("OLD-VX")],
      co2Events: [mkCo2(500)],
      appLogs: [mkApp("OLD-APP")]
    });
    await mon.setLogsTabActive(true);

    // Server restarts: tgSeq/appSeq regressed, vxSeq happens to equal 4 (omitted in cursored response!),
    // and co2Seq already reached 3 (> 2, so cursored response only had entry #3).
    responseQueue.push(
      {
        bootId: "boot-2",
        tgSeq: 3,
        vxSeq: 4,
        co2Seq: 3,
        appSeq: 5,
        telegrams: [mkTg("NEW-TG-3")],
        // valloxEvents intentionally omitted because sinceVxSeq == 4 == vxSeq
        co2Events: [mkCo2(703)],
        appLogs: [mkApp("NEW-APP-5")]
      },
      // Expected follow-up un-cursored /api/logs fetch returns complete post-restart buffers
      {
        bootId: "boot-2",
        tgSeq: 3,
        vxSeq: 4,
        co2Seq: 3,
        appSeq: 5,
        telegrams: [mkTg("NEW-TG-3"), mkTg("NEW-TG-2")],
        valloxEvents: [mkVx("NEW-VX-4"), mkVx("NEW-VX-3")],
        co2Events: [mkCo2(703), mkCo2(702), mkCo2(701)],
        appLogs: [mkApp("NEW-APP-5")]
      }
    );

    await mon.refreshLogsIfActive();

    assert.deepEqual(fetchCalls, [
      "/api/logs",
      "/api/logs?tgSeq=50&vxSeq=4&co2Seq=2&appSeq=80",
      "/api/logs"
    ]);
    assert.match(els.get("telegram-log").innerHTML, /NEW-TG-3[\s\S]*NEW-TG-2/);
    assert.doesNotMatch(els.get("telegram-log").innerHTML, /OLD-TG/);
    assert.match(els.get("vallox-log").innerHTML, /NEW-VX-4[\s\S]*NEW-VX-3/);
    assert.match(els.get("co2-log").innerHTML, /703\.0 ppm[\s\S]*702\.0 ppm[\s\S]*701\.0 ppm/);
    assert.match(els.get("app-log").innerHTML, /NEW-APP-5/);

    // Subsequent poll uses the refreshed post-restart cursors
    responseQueue.push({
      bootId: "boot-2",
      tgSeq: 3,
      vxSeq: 4,
      co2Seq: 3,
      appSeq: 5
    });
    await mon.refreshLogsIfActive();
    assert.equal(fetchCalls[3], "/api/logs?tgSeq=3&vxSeq=4&co2Seq=3&appSeq=5");
  });

  it("detects restart via bootId change even when all four post-restart seqs exceed pre-restart cursors", async () => {
    const mon = await loadFreshBusMonitor();

    responseQueue.push({
      bootId: "boot-A",
      tgSeq: 2,
      vxSeq: 2,
      co2Seq: 2,
      appSeq: 2,
      telegrams: [mkTg("BOOT-A-TG")],
      valloxEvents: [mkVx("BOOT-A-VX")],
      co2Events: [mkCo2(550)],
      appLogs: [mkApp("BOOT-A-APP")]
    });
    await mon.setLogsTabActive(true);

    // New server boot already has higher sequences on every stream (seqRegressed is false, only bootId changed)
    responseQueue.push(
      {
        bootId: "boot-B",
        tgSeq: 10,
        vxSeq: 10,
        co2Seq: 10,
        appSeq: 10,
        telegrams: [mkTg("PARTIAL-TG")],
        valloxEvents: [mkVx("PARTIAL-VX")],
        co2Events: [mkCo2(810)],
        appLogs: [mkApp("PARTIAL-APP")]
      },
      {
        bootId: "boot-B",
        tgSeq: 10,
        vxSeq: 10,
        co2Seq: 10,
        appSeq: 10,
        telegrams: [mkTg("BOOT-B-TG-FULL")],
        valloxEvents: [mkVx("BOOT-B-VX-FULL")],
        co2Events: [mkCo2(810), mkCo2(801)],
        appLogs: [mkApp("BOOT-B-APP-FULL")]
      }
    );

    await mon.refreshLogsIfActive();

    assert.deepEqual(fetchCalls, [
      "/api/logs",
      "/api/logs?tgSeq=2&vxSeq=2&co2Seq=2&appSeq=2",
      "/api/logs"
    ]);
    assert.match(els.get("telegram-log").innerHTML, /BOOT-B-TG-FULL/);
    assert.doesNotMatch(els.get("telegram-log").innerHTML, /BOOT-A-TG/);
    assert.match(els.get("vallox-log").innerHTML, /BOOT-B-VX-FULL/);
    assert.match(els.get("co2-log").innerHTML, /810\.0 ppm[\s\S]*801\.0 ppm/);
    assert.match(els.get("app-log").innerHTML, /BOOT-B-APP-FULL/);
  });

  it("preserves prior cursors and retries full sync if the post-restart re-fetch transiently fails", async () => {
    const mon = await loadFreshBusMonitor();

    responseQueue.push({
      bootId: "boot-1",
      tgSeq: 20,
      vxSeq: 5,
      co2Seq: 4,
      appSeq: 15,
      telegrams: [mkTg("BEFORE-TG")],
      valloxEvents: [mkVx("BEFORE-VX")],
      co2Events: [mkCo2(600)],
      appLogs: [mkApp("BEFORE-APP")]
    });
    await mon.setLogsTabActive(true);

    // First post-restart poll detects restart, but follow-up /api/logs throws a network error
    responseQueue.push(
      {
        bootId: "boot-2",
        tgSeq: 1,
        vxSeq: 5,
        co2Seq: 4,
        appSeq: 2,
        telegrams: [mkTg("PARTIAL")]
      },
      new Error("Temporary 503 during restart")
    );
    await mon.refreshLogsIfActive();

    // Existing panels must remain intact until full re-sync succeeds
    assert.match(els.get("telegram-log").innerHTML, /BEFORE-TG/);
    assert.match(els.get("vallox-log").innerHTML, /BEFORE-VX/);

    // Next poll still uses pre-restart cursors, detects restart again, and completes full re-sync
    responseQueue.push(
      {
        bootId: "boot-2",
        tgSeq: 2,
        vxSeq: 5,
        co2Seq: 4,
        appSeq: 3,
        telegrams: [mkTg("PARTIAL-2")]
      },
      {
        bootId: "boot-2",
        tgSeq: 2,
        vxSeq: 5,
        co2Seq: 4,
        appSeq: 3,
        telegrams: [mkTg("RECOVERED-TG")],
        valloxEvents: [mkVx("RECOVERED-VX")],
        co2Events: [mkCo2(650)],
        appLogs: [mkApp("RECOVERED-APP")]
      }
    );
    await mon.refreshLogsIfActive();

    assert.equal(fetchCalls[3], "/api/logs?tgSeq=20&vxSeq=5&co2Seq=4&appSeq=15");
    assert.equal(fetchCalls[4], "/api/logs");
    assert.match(els.get("telegram-log").innerHTML, /RECOVERED-TG/);
    assert.match(els.get("vallox-log").innerHTML, /RECOVERED-VX/);
    assert.match(els.get("co2-log").innerHTML, /650\.0 ppm/);
    assert.match(els.get("app-log").innerHTML, /RECOVERED-APP/);
  });

  it("prepends incremental log entries via insertAdjacentHTML and trims tail without rewriting innerHTML", async () => {
    function createIncrementalEl() {
      let innerHtmlWrites = 0;
      let insertCalls = 0;
      let removedCount = 0;
      const rows = [];
      const makeChild = (html) => ({
        html,
        remove() {
          const idx = rows.indexOf(this);
          if (idx >= 0) {
            rows.splice(idx, 1);
            removedCount++;
          }
        }
      });
      return {
        addEventListener() {},
        get innerHtmlWrites() { return innerHtmlWrites; },
        get insertCalls() { return insertCalls; },
        get removedCount() { return removedCount; },
        get children() { return rows; },
        get lastElementChild() { return rows.length ? rows[rows.length - 1] : null; },
        get innerHTML() { return rows.map((r) => r.html).join(""); },
        set innerHTML(html) {
          innerHtmlWrites++;
          rows.length = 0;
          const matches = String(html).match(/<div class="[^"]+">[\s\S]*?<\/div>/g) || [];
          for (const m of matches) rows.push(makeChild(m));
        },
        insertAdjacentHTML(pos, html) {
          assert.equal(pos, "afterbegin");
          insertCalls++;
          const matches = String(html).match(/<div class="[^"]+">[\s\S]*?<\/div>/g) || [];
          for (let i = matches.length - 1; i >= 0; i--) {
            rows.unshift(makeChild(matches[i]));
          }
        }
      };
    }

    const tgEl = createIncrementalEl();
    els.set("telegram-log", tgEl);

    const mon = await loadFreshBusMonitor();
    const initial100 = Array.from({ length: 100 }, (_, i) => mkTg(`TG-${100 - i}`));
    responseQueue.push({
      bootId: "boot-1",
      tgSeq: 100,
      vxSeq: 0,
      co2Seq: 0,
      appSeq: 0,
      telegrams: initial100,
      valloxEvents: [],
      co2Events: [],
      appLogs: []
    });

    await mon.setLogsTabActive(true);
    assert.equal(tgEl.innerHtmlWrites, 1);
    assert.equal(tgEl.children.length, 100);

    // Incremental poll adds 2 new telegrams: must use insertAdjacentHTML + trim 2 tail nodes, 0 extra innerHTML writes
    responseQueue.push({
      bootId: "boot-1",
      tgSeq: 102,
      vxSeq: 0,
      co2Seq: 0,
      appSeq: 0,
      telegrams: [mkTg("TG-102"), mkTg("TG-101")]
    });

    await mon.refreshLogsIfActive();
    assert.equal(tgEl.innerHtmlWrites, 1, "Incremental prepend must not rewrite innerHTML");
    assert.equal(tgEl.insertCalls, 1);
    assert.equal(tgEl.removedCount, 2, "Overflowing rows beyond maxItems must be trimmed from the tail");
    assert.equal(tgEl.children.length, 100);
    assert.match(tgEl.children[0].html, /TG-102/);
    assert.match(tgEl.children[1].html, /TG-101/);
    assert.match(tgEl.children[99].html, /TG-3/);
  });
});
