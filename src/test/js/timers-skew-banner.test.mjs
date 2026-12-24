import { describe, it, beforeEach } from "node:test";
import assert from "node:assert/strict";

function createClassList() {
  const set = new Set();
  return {
    add(...cls) { cls.forEach((c) => set.add(c)); },
    remove(...cls) { cls.forEach((c) => set.delete(c)); },
    toggle(c, force) {
      if (force === undefined) {
        if (set.has(c)) { set.delete(c); return false; }
        set.add(c); return true;
      }
      if (force) { set.add(c); return true; }
      set.delete(c); return false;
    },
    contains(c) { return set.has(c); }
  };
}

function createFakeEl() {
  const classList = createClassList();
  return {
    classList,
    dataset: {},
    textContent: "",
    innerHTML: "",
    children: [],
    querySelector() { return { addEventListener() {} }; },
    appendChild(child) { this.children.push(child); return child; }
  };
}

const byId = new Map([
  ["banner-timers-finetune-skew", createFakeEl()],
  ["banner-timers-finetune-desc", createFakeEl()],
  ["banner-timers-finetune-desc-mobile", createFakeEl()],
  ["timers-table-body", createFakeEl()]
]);

globalThis.document = {
  getElementById(id) { return byId.get(id) || null; },
  createElement() { return createFakeEl(); }
};

const { evaluateTimerEditSkewWarning, renderTimersFromState, invalidateTimersView } =
  await import("../../main/resources/static/js/timers/timers.js");

const TALLINN = "Europe/Tallinn";
const ROOMS = [
  { id: "vannituba", name: "Vannituba", home: true },
  { id: "elutuba", name: "Elutuba", home: true },
  { id: "magamistuba", name: "Magamistuba", home: false }
];
const BAOS_TIMERS = [
  { id: 1, enabled: true, dpt: "9.001", roomId: "elutuba", hour: 5, minute: 30, targetValue: 20.5, daysOfWeek: ["thu"] },
  { id: 2, enabled: true, dpt: "9.001", roomId: "vannituba", hour: 6, minute: 0, targetValue: 24.0, daysOfWeek: ["thu"] },
  { id: 3, enabled: true, dpt: "9.001", roomId: "magamistuba", hour: 7, minute: 0, targetValue: 21.0, daysOfWeek: ["thu"] }
];

// 2026-12-24 in Europe/Tallinn is UTC+2
const tallinnDate = (hh, mm) => new Date(Date.UTC(2026, 11, 24, hh - 2, mm, 0));

describe("Timers view Heating Finetune skew warning banner", () => {
  beforeEach(() => {
    invalidateTimersView();
    byId.get("banner-timers-finetune-skew").classList.add("hidden");
    byId.get("banner-timers-finetune-desc").textContent = "";
    byId.get("banner-timers-finetune-desc-mobile").textContent = "";
  });

  it("hides banner when disabled, waiting, excluded, stale date, or outside 05:29-22:58", () => {
    const base = {
      enabled: true,
      controlMode: false,
      waitingForCycle: false,
      excludeCurrentDay: false,
      predictionDate: "2026-12-24"
    };

    assert.equal(evaluateTimerEditSkewWarning(null, ROOMS, BAOS_TIMERS, tallinnDate(11, 40), TALLINN).show, false);
    assert.equal(evaluateTimerEditSkewWarning({ ...base, enabled: false }, ROOMS, BAOS_TIMERS, tallinnDate(11, 40), TALLINN).show, false);
    assert.equal(evaluateTimerEditSkewWarning({ ...base, waitingForCycle: true }, ROOMS, BAOS_TIMERS, tallinnDate(11, 40), TALLINN).show, false);
    assert.equal(evaluateTimerEditSkewWarning({ ...base, excludeCurrentDay: true }, ROOMS, BAOS_TIMERS, tallinnDate(11, 40), TALLINN).show, false);
    assert.equal(evaluateTimerEditSkewWarning({ ...base, predictionDate: "2026-12-23" }, ROOMS, BAOS_TIMERS, tallinnDate(11, 40), TALLINN).show, false);

    // Safe overnight window: 05:28 and 22:59
    assert.equal(evaluateTimerEditSkewWarning(base, ROOMS, BAOS_TIMERS, tallinnDate(5, 28), TALLINN).show, false);
    assert.equal(evaluateTimerEditSkewWarning(base, ROOMS, BAOS_TIMERS, tallinnDate(22, 59), TALLINN).show, false);
    assert.equal(evaluateTimerEditSkewWarning(base, ROOMS, BAOS_TIMERS, tallinnDate(23, 15), TALLINN).show, false);

    // Boundaries inside active window: 05:29 and 22:58
    assert.equal(evaluateTimerEditSkewWarning(base, ROOMS, BAOS_TIMERS, tallinnDate(5, 29), TALLINN).show, true);
    assert.equal(evaluateTimerEditSkewWarning(base, ROOMS, BAOS_TIMERS, tallinnDate(22, 58), TALLINN).show, true);
  });

  it("lists active Home rooms (Elutuba & Vannituba, excluding Away Magamistuba) in Observe mode", () => {
    const res = evaluateTimerEditSkewWarning(
      { enabled: true, controlMode: false, waitingForCycle: false, excludeCurrentDay: false, predictionDate: "2026-12-24" },
      ROOMS,
      BAOS_TIMERS,
      tallinnDate(11, 40),
      TALLINN
    );
    assert.equal(res.show, true);
    assert.match(res.desktopText, /Elutuba and Vannituba/);
    assert.doesNotMatch(res.desktopText, /Magamistuba/);
    assert.match(res.desktopText, /22:59–05:28/);
  });

  it("shows post-cutoff Control mode guidance with exact cutoff time and extending-later exception", () => {
    const res = evaluateTimerEditSkewWarning(
      {
        enabled: true,
        controlMode: true,
        waitingForCycle: false,
        excludeCurrentDay: false,
        predictionDate: "2026-12-24",
        controlCutoffTriggered: true,
        controlCutoffExecutedTime: "09:15"
      },
      ROOMS,
      BAOS_TIMERS,
      tallinnDate(11, 40),
      TALLINN
    );
    assert.equal(res.show, true);
    assert.match(res.desktopText, /Vannituba/);
    assert.match(res.desktopText, /before 09:15/);
    assert.match(res.desktopText, /extending Elutuba's cutoff later is safe/);
    assert.match(res.mobileText, /before 09:15/);
  });

  it("renders and hides the DOM banner in renderTimersFromState even when timer rows are unchanged", () => {
    const state = {
      timers: BAOS_TIMERS,
      coolingTimers: [],
      valloxTempTimers: [],
      rooms: ROOMS,
      timerTargets: [],
      server: { timeZone: TALLINN },
      apartment: {
        heatingFinetune: {
          enabled: true,
          controlMode: false,
          waitingForCycle: false,
          excludeCurrentDay: false,
          predictionDate: "2026-12-24"
        }
      }
    };
    const now = tallinnDate(11, 40);
    renderTimersFromState(state, now);
    assert.equal(byId.get("banner-timers-finetune-skew").classList.contains("hidden"), false);
    assert.match(byId.get("banner-timers-finetune-desc").textContent, /Elutuba and Vannituba/);

    // Marking Exclude today hides the banner immediately even with identical timers
    state.apartment.heatingFinetune = { ...state.apartment.heatingFinetune, excludeCurrentDay: true };
    renderTimersFromState(state, now);
    assert.equal(byId.get("banner-timers-finetune-skew").classList.contains("hidden"), true);
  });
});
