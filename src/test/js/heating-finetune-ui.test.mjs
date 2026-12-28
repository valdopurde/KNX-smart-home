import { describe, it, beforeEach, after } from "node:test";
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

function createFakeEl(tagName = "div") {
  const listeners = new Map();
  const attrs = new Map();
  const classList = createClassList();
  const el = {
    tagName: tagName.toUpperCase(),
    checked: false,
    disabled: false,
    value: "",
    textContent: "",
    innerHTML: "",
    children: [],
    classList,
    setAttribute(k, v) { attrs.set(k, String(v)); },
    getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
    removeAttribute(k) { attrs.delete(k); },
    addEventListener(type, fn) {
      const list = listeners.get(type) || [];
      list.push(fn);
      listeners.set(type, list);
    },
    async dispatch(type) {
      const list = listeners.get(type) || [];
      for (const fn of list) {
        await fn({ target: el });
      }
    },
    appendChild(child) { this.children.push(child); return child; },
    remove() {}
  };
  return el;
}

const byId = new Map([
  ["toggle-heating-finetune", createFakeEl("input")],
  ["btn-finetune-observe", createFakeEl("button")],
  ["btn-finetune-control", createFakeEl("button")],
  ["finetune-predicted-time", createFakeEl("div")],
  ["finetune-control-status", createFakeEl("div")],
  ["finetune-meta", createFakeEl("div")],
  ["finetune-target-val", createFakeEl("div")],
  ["slider-finetune-target", createFakeEl("input")],
  ["btn-finetune-target-dec", createFakeEl("button")],
  ["btn-finetune-target-inc", createFakeEl("button")],
  ["btn-finetune-exclude", createFakeEl("button")],
  ["btn-finetune-save", createFakeEl("button")],
  ["finetune-stats", createFakeEl("span")],
  ["home-alert-banners", createFakeEl("div")],
  ["banner-finetune-timer", createFakeEl("div")],
  ["banner-finetune-timer-desc", createFakeEl("div")],
  ["banner-finetune-timer-desc-mobile", createFakeEl("div")],
  ["toast-container", createFakeEl("div")]
]);

globalThis.document = {
  title: "",
  getElementById(id) { return byId.get(id) || null; },
  createElement(tag) { return createFakeEl(tag); },
  querySelector() { return null; }
};

const realFetch = globalThis.fetch;
let fetchCalls = [];
let nextResponse = { ok: true, enabled: true, targetTempC: 20.8, waitingForCycle: true, excludeCurrentDay: false };
globalThis.fetch = async (url, opts = {}) => {
  fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
  return {
    ok: true,
    status: 200,
    async json() { return nextResponse; }
  };
};

let currentState = {
  apartment: {
    heatingFinetune: {
      enabled: false,
      targetTempC: 20.8,
      waitingForCycle: false,
      excludeCurrentDay: false,
      trainedDays: 0,
      excludedDays: 0
    }
  },
  connections: { vallox: {} }
};

const { createStore } = await import("../../main/ts/core/store.ts");
const { initSettings, renderSettings, classifyFinetuneMae } =
  await import("../../main/ts/settings/settings.ts");
const { formatHeatingFinetuneBanner, renderApartment } =
  await import("../../main/ts/dashboard/ventilation.ts");

const store = createStore(currentState);
store.subscribe(["apartment"], (nextState) => {
  currentState = nextState;
});
initSettings(store);

describe("Heating Finetune Settings UI", () => {
  beforeEach(() => {
    fetchCalls = [];
    currentState = {
      apartment: {
        heatingFinetune: {
          enabled: false,
          targetTempC: 20.8,
          waitingForCycle: false,
          excludeCurrentDay: false,
          trainedDays: 0,
          excludedDays: 0
        }
      },
      connections: { vallox: {} }
    };
    store.setState(currentState);
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("shows Disabled when off and Waiting for 05:30 cycle when enabled for the first time", async () => {
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);
    assert.equal(byId.get("finetune-predicted-time").textContent, "Disabled");
    assert.equal(byId.get("btn-finetune-exclude").disabled, true);

    nextResponse = {
      ok: true,
      enabled: true,
      targetTempC: 20.8,
      waitingForCycle: true,
      excludeCurrentDay: false,
      trainedDays: 0,
      excludedDays: 0
    };
    const toggle = byId.get("toggle-heating-finetune");
    toggle.checked = true;
    await toggle.dispatch("change");

    assert.equal(fetchCalls.length, 1);
    assert.equal(fetchCalls[0].url, "/api/apartment/heating-finetune");
    assert.deepEqual(fetchCalls[0].body, { enabled: true });
    assert.equal(byId.get("finetune-predicted-time").textContent, "Waiting for 05:30 cycle");
    assert.equal(byId.get("btn-finetune-exclude").disabled, false);
  });

  it("renders predicted end time, weather metadata, target save, and exclude-today toggle", async () => {
    currentState.apartment.heatingFinetune = {
      enabled: true,
      targetTempC: 20.8,
      waitingForCycle: false,
      excludeCurrentDay: false,
      predictionDate: "2026-12-20",
      predictedEndMin: 620,
      predictedEndTime: "10:20",
      currentScheduledEndMin: 645,
      currentScheduledEndTime: "10:45",
      deltaMinutes: -25,
      startTempElutubaC: 20.3,
      calibratedOutTempC: 1.1,
      valloxOffsetC: 0.7,
      valloxOffsetSamples: 5,
      forecastSolarSouthKwh: 1.8,
      trainedDays: 14,
      excludedDays: 1,
      maeC: 0.18
    };
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);

    assert.equal(byId.get("finetune-predicted-time").textContent, "10:20");
    assert.equal(byId.get("finetune-meta").textContent, "05:30: 20.3°C · Out: +1.1°C · Sun: 1.8 kWh/m²");
    assert.equal(
      byId.get("finetune-stats").innerHTML,
      '14 days · <span class="finetune-mae is-mae-good">MAE ±0.18°C</span>'
    );

    // Stepper bumps target temp 20.80 -> 20.81 and slider dials exact 20.86 °C
    assert.equal(byId.get("btn-finetune-save").disabled, true);
    await byId.get("btn-finetune-target-inc").dispatch("click");
    assert.equal(byId.get("finetune-target-val").textContent, "20.81 °C");
    assert.equal(byId.get("btn-finetune-save").disabled, false);

    byId.get("slider-finetune-target").value = "20.86";
    await byId.get("slider-finetune-target").dispatch("input");
    assert.equal(byId.get("finetune-target-val").textContent, "20.86 °C");

    nextResponse = { ...currentState.apartment.heatingFinetune, targetTempC: 20.86 };
    await byId.get("btn-finetune-save").dispatch("click");
    assert.deepEqual(fetchCalls[0].body, { targetTempC: 20.86 });

    // Exclude today requires confirmation on first click
    const excludeBtn = byId.get("btn-finetune-exclude");
    assert.equal(excludeBtn.textContent, "Exclude today");
    assert.equal(excludeBtn.classList.contains("is-confirming"), false);
    await excludeBtn.dispatch("click");
    assert.equal(fetchCalls.length, 1);
    assert.equal(excludeBtn.textContent, "Confirm?");
    assert.equal(excludeBtn.classList.contains("is-confirming"), true);

    // Re-rendering with unchanged state preserves confirmation prompt
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);
    assert.equal(excludeBtn.textContent, "Confirm?");
    assert.equal(excludeBtn.classList.contains("is-confirming"), true);

    // Blurring resets confirmation without sending request
    await excludeBtn.dispatch("blur");
    assert.equal(fetchCalls.length, 1);
    assert.equal(excludeBtn.textContent, "Exclude today");
    assert.equal(excludeBtn.classList.contains("is-confirming"), false);

    // Confirming on second click sends excludeCurrentDay: true
    nextResponse = { ...currentState.apartment.heatingFinetune, targetTempC: 20.9, excludeCurrentDay: true };
    await excludeBtn.dispatch("click");
    assert.equal(fetchCalls.length, 1);
    assert.equal(excludeBtn.textContent, "Confirm?");
    await excludeBtn.dispatch("click");
    assert.equal(fetchCalls.length, 2);
    assert.deepEqual(fetchCalls[1].body, { excludeCurrentDay: true });
    assert.equal(excludeBtn.textContent, "Today excluded");
    assert.equal(excludeBtn.classList.contains("is-excluded"), true);
    assert.equal(excludeBtn.classList.contains("is-confirming"), false);

    // Clicking Today excluded sends excludeCurrentDay: false without extra prompt
    nextResponse = { ...currentState.apartment.heatingFinetune, targetTempC: 20.9, excludeCurrentDay: false };
    await excludeBtn.dispatch("click");
    assert.equal(fetchCalls.length, 3);
    assert.deepEqual(fetchCalls[2].body, { excludeCurrentDay: false });
    assert.equal(excludeBtn.textContent, "Exclude today");
    assert.equal(excludeBtn.classList.contains("is-excluded"), false);
  });

  it("gates Observe/Control 2-way sub-toggle on master switch and renders control cutoff status", async () => {
    // Master OFF -> both mode buttons disabled
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);
    const observeBtn = byId.get("btn-finetune-observe");
    const controlBtn = byId.get("btn-finetune-control");
    const statusEl = byId.get("finetune-control-status");
    assert.equal(observeBtn.disabled, true);
    assert.equal(controlBtn.disabled, true);
    assert.equal(observeBtn.classList.contains("active-observe"), true);
    assert.equal(controlBtn.classList.contains("active-control"), false);

    // Master ON in Observe mode -> sub-toggle unlocked, clicking Control posts { controlMode: true }
    currentState.apartment.heatingFinetune = {
      enabled: true,
      controlMode: false,
      targetTempC: 20.8,
      waitingForCycle: false,
      predictedEndMin: 555,
      predictedEndTime: "09:15",
      trainedDays: 5,
      excludedDays: 0
    };
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);
    assert.equal(observeBtn.disabled, false);
    assert.equal(controlBtn.disabled, false);
    assert.equal(statusEl.classList.contains("hidden"), true);

    nextResponse = {
      ...currentState.apartment.heatingFinetune,
      controlMode: true,
      controlCutoffMin: 555,
      controlCutoffTime: "09:15",
      controlCutoffTriggered: false
    };
    // First click on Control prompts Confirm? without posting
    await controlBtn.dispatch("click");
    assert.equal(fetchCalls.length, 0);
    assert.equal(controlBtn.textContent, "Confirm?");
    assert.equal(controlBtn.classList.contains("is-confirming"), true);

    // SSE re-render preserves Confirm? prompt
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);
    assert.equal(controlBtn.textContent, "Confirm?");
    assert.equal(controlBtn.classList.contains("is-confirming"), true);

    // Blur cancels confirmation without posting
    await controlBtn.dispatch("blur");
    assert.equal(fetchCalls.length, 0);
    assert.equal(controlBtn.textContent, "Control");
    assert.equal(controlBtn.classList.contains("is-confirming"), false);

    // Two clicks on Control confirms and posts { controlMode: true }
    await controlBtn.dispatch("click");
    assert.equal(fetchCalls.length, 0);
    assert.equal(controlBtn.textContent, "Confirm?");
    await controlBtn.dispatch("click");
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0].body, { controlMode: true });
    assert.equal(controlBtn.textContent, "Control");
    assert.equal(controlBtn.classList.contains("is-confirming"), false);
    assert.equal(controlBtn.classList.contains("active-control"), true);
    assert.equal(observeBtn.classList.contains("active-observe"), false);
    assert.equal(statusEl.textContent, "Scheduled: Elutuba → Away at 09:15");
    assert.equal(statusEl.classList.contains("hidden"), false);

    // Executed state updates readout cleanly
    currentState.apartment.heatingFinetune = {
      ...nextResponse,
      controlCutoffTriggered: true,
      controlCutoffExecutedTime: "09:15"
    };
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);
    assert.equal(statusEl.textContent, "Elutuba set Away at 09:15");

    // Switching back to Observe also requires two clicks (Confirm? guard)
    nextResponse = { ...currentState.apartment.heatingFinetune, controlMode: false, controlCutoffTime: null };
    await observeBtn.dispatch("click");
    assert.equal(fetchCalls.length, 1);
    assert.equal(observeBtn.textContent, "Confirm?");
    assert.equal(observeBtn.classList.contains("is-confirming"), true);
    await observeBtn.dispatch("click");
    assert.equal(fetchCalls.length, 2);
    assert.deepEqual(fetchCalls[1].body, { controlMode: false });
    assert.equal(observeBtn.textContent, "Observe");
    assert.equal(observeBtn.classList.contains("is-confirming"), false);
    assert.equal(observeBtn.classList.contains("active-observe"), true);
    assert.equal(statusEl.classList.contains("hidden"), true);
  });

  it("classifies and colors MAE across great, okay, and bad thresholds", () => {
    assert.equal(classifyFinetuneMae(0.07), "is-mae-good");
    assert.equal(classifyFinetuneMae(0.20), "is-mae-good");
    assert.equal(classifyFinetuneMae(0.204), "is-mae-good");
    assert.equal(classifyFinetuneMae(0.206), "is-mae-warn");
    assert.equal(classifyFinetuneMae(0.21), "is-mae-warn");
    assert.equal(classifyFinetuneMae(0.40), "is-mae-warn");
    assert.equal(classifyFinetuneMae(0.41), "is-mae-bad");
    assert.equal(classifyFinetuneMae(0.65), "is-mae-bad");
    assert.equal(classifyFinetuneMae(null), "");
    assert.equal(classifyFinetuneMae(Number.NaN), "");
    assert.equal(classifyFinetuneMae(-0.1), "");

    const base = {
      enabled: true,
      targetTempC: 20.8,
      waitingForCycle: false,
      trainedDays: 10,
      excludedDays: 0
    };

    renderSettings({}, {}, {}, {}, { ...base, maeC: 0.07 });
    assert.equal(
      byId.get("finetune-stats").innerHTML,
      '10 days · <span class="finetune-mae is-mae-good">MAE ±0.07°C</span>'
    );

    renderSettings({}, {}, {}, {}, { ...base, maeC: 0.32 });
    assert.equal(
      byId.get("finetune-stats").innerHTML,
      '10 days · <span class="finetune-mae is-mae-warn">MAE ±0.32°C</span>'
    );

    renderSettings({}, {}, {}, {}, { ...base, maeC: 0.55 });
    assert.equal(
      byId.get("finetune-stats").innerHTML,
      '10 days · <span class="finetune-mae is-mae-bad">MAE ±0.55°C</span>'
    );

    renderSettings({}, {}, {}, {}, { ...base, maeC: null });
    assert.equal(byId.get("finetune-stats").innerHTML, "10 days");
  });

  it("shows homepage warning banner only when enabled in Control mode and predicted end exceeds Elutuba timer", () => {
    const base = {
      enabled: true,
      controlMode: true,
      waitingForCycle: false,
      predictedEndMin: 735,
      predictedEndTime: "12:15",
      currentScheduledEndMin: 645,
      currentScheduledEndTime: "10:45"
    };

    const shown = formatHeatingFinetuneBanner(base);
    assert.equal(shown.show, true);
    assert.match(shown.description, /12:15/);
    assert.match(shown.description, /10:45/);
    assert.equal(shown.mobileDescription, "Predicted 12:15 > timer 10:45");

    assert.equal(formatHeatingFinetuneBanner({ ...base, enabled: false }).show, false);
    assert.equal(formatHeatingFinetuneBanner({ ...base, controlMode: false }).show, false);
    assert.equal(formatHeatingFinetuneBanner({ ...base, waitingForCycle: true }).show, false);
    assert.equal(formatHeatingFinetuneBanner({
      ...base,
      currentScheduledEndMin: 735,
      currentScheduledEndTime: "12:15"
    }).show, false);
    assert.equal(formatHeatingFinetuneBanner({
      ...base,
      currentScheduledEndMin: 900,
      currentScheduledEndTime: "15:00"
    }).show, false);

    const container = byId.get("home-alert-banners");
    const banner = byId.get("banner-finetune-timer");
    renderApartment({ heatingFinetune: base }, { connected: true, filterChangeDue: false }, "live");
    assert.equal(banner.classList.contains("hidden"), false);
    assert.equal(container.classList.contains("hidden"), false);
    assert.match(byId.get("banner-finetune-timer-desc").textContent, /12:15.*10:45/);

    renderApartment({
      heatingFinetune: { ...base, currentScheduledEndMin: 900, currentScheduledEndTime: "15:00" }
    }, { connected: true, filterChangeDue: false }, "live");
    assert.equal(banner.classList.contains("hidden"), true);
    assert.equal(container.classList.contains("hidden"), true);
  });

  it("disables all controls and blocks overlapping POSTs while toggle save is in flight", async () => {
    currentState.apartment.heatingFinetune = {
      enabled: true,
      controlMode: false,
      targetTempC: 20.8,
      waitingForCycle: false,
      excludeCurrentDay: false,
      predictedEndMin: 555,
      predictedEndTime: "09:15",
      trainedDays: 5,
      excludedDays: 0
    };
    renderSettings({}, {}, {}, {}, currentState.apartment.heatingFinetune);

    const toggle = byId.get("toggle-heating-finetune");
    const observeBtn = byId.get("btn-finetune-observe");
    const controlBtn = byId.get("btn-finetune-control");
    const excludeBtn = byId.get("btn-finetune-exclude");
    const slider = byId.get("slider-finetune-target");
    const saveBtn = byId.get("btn-finetune-save");

    // Make target dirty before toggling off so saveBtn would otherwise be clickable
    slider.value = "21.00";
    await slider.dispatch("input");
    assert.equal(saveBtn.disabled, false);

    const prevFetch = globalThis.fetch;
    let finishToggle;
    globalThis.fetch = (url, opts = {}) => {
      fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
      return new Promise((resolve) => {
        finishToggle = () => resolve({
          ok: true,
          status: 200,
          async json() { return { ...currentState.apartment.heatingFinetune, enabled: false }; }
        });
      });
    };

    try {
      toggle.checked = false;
      const togglePromise = toggle.dispatch("change");

      // Immediately while toggle POST is in flight, every control must be disabled
      assert.equal(fetchCalls.length, 1);
      assert.equal(toggle.disabled, true);
      assert.equal(observeBtn.disabled, true);
      assert.equal(controlBtn.disabled, true);
      assert.equal(excludeBtn.disabled, true);
      assert.equal(slider.disabled, true);
      assert.equal(saveBtn.disabled, true);

      // Attempting overlapping actions while busy must NOT issue additional POSTs
      await saveBtn.dispatch("click");
      await controlBtn.dispatch("click");
      await controlBtn.dispatch("click");
      await excludeBtn.dispatch("click");
      await excludeBtn.dispatch("click");
      assert.equal(fetchCalls.length, 1, "No overlapping POSTs allowed while toggle save is in flight");

      finishToggle();
      await togglePromise;
      assert.equal(toggle.disabled, false);
      assert.equal(toggle.checked, false);
    } finally {
      globalThis.fetch = prevFetch;
    }
  });
});
