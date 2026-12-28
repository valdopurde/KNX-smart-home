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
  let _className = "";
  const classList = createClassList();
  const el = {
    tagName: tagName.toUpperCase(),
    checked: false,
    disabled: false,
    value: "",
    min: "",
    textContent: "",
    children: [],
    classList,
    get className() { return _className; },
    set className(v) { _className = String(v); },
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
    appendChild(child) {
      this.children.push(child);
      return child;
    },
    remove() {}
  };
  return el;
}

const byId = new Map([
  ["toggle-vacation-mode", createFakeEl("input")],
  ["input-vacation-start", createFakeEl("input")],
  ["input-vacation-end", createFakeEl("input")],
  ["btn-vacation-save", createFakeEl("button")],
  ["vacation-status-sub", createFakeEl("div")],
  ["vacation-hint", createFakeEl("span")],
  ["home-alert-banners", createFakeEl("div")],
  ["banner-vacation-mode", createFakeEl("div")],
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
let nextResponse = { ok: true, enabled: false, startAt: null, endAt: null, startTriggered: false, phase: "off" };
let failNextFetch = false;
globalThis.fetch = async (url, opts = {}) => {
  fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
  if (failNextFetch) {
    failNextFetch = false;
    return {
      ok: false,
      status: 502,
      async json() { return { error: "KNX tunnel disconnected" }; }
    };
  }
  return {
    ok: true,
    status: 200,
    async json() { return nextResponse; }
  };
};

let currentState = {
  apartment: { vacationMode: { enabled: false, startAt: null, endAt: null, startTriggered: false, phase: "off" } },
  connections: { vallox: {} }
};
let callbackPayload = null;

const { createStore } = await import("../../main/ts/core/store.ts");
const {
  initSettings,
  renderSettings,
  validateVacationDraft,
  formatVacationDuration,
  refreshPastVacationDraftDates,
  parseLocalDateTimeInput
} = await import("../../main/ts/settings/settings.ts");
const { formatVacationBanner, renderApartment } =
  await import("../../main/ts/dashboard/ventilation.ts");

const store = createStore(currentState);
store.subscribe(["apartment"], (nextState) => {
  currentState = nextState;
  callbackPayload = nextState.apartment?.vacationMode ?? null;
});
initSettings(store);

describe("Vacation Mode Settings UI & Home banner", () => {
  beforeEach(() => {
    fetchCalls = [];
    failNextFetch = false;
    currentState = {
      apartment: { vacationMode: { enabled: false, startAt: null, endAt: null, startTriggered: false, phase: "off" } },
      connections: { vallox: {} }
    };
    store.setState(currentState);
    callbackPayload = null;
    renderSettings({}, {}, {}, currentState.apartment.vacationMode);
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("validates past dates, ordering, and active-phase end edits", () => {
    const now = new Date(2026, 11, 20, 10, 0, 0, 0);

    const pastStart = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-20T10:00",
      draftEnd: "2026-12-21T10:00",
      live: { enabled: false },
      now
    });
    assert.equal(pastStart.canSave, false);
    assert.equal(pastStart.isError, true);

    const endBeforeStart = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-21T10:00",
      draftEnd: "2026-12-21T09:00",
      live: { enabled: false },
      now
    });
    assert.equal(endBeforeStart.canSave, false);
    assert.equal(endBeforeStart.isError, true);

    const validNew = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-21T10:00",
      draftEnd: "2026-12-25T18:00",
      live: { enabled: false },
      now
    });
    assert.equal(validNew.canSave, true);
    assert.equal(validNew.isError, false);

    const activeExtend = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-19T10:00",
      draftEnd: "2026-12-26T18:00",
      live: { enabled: true, startTriggered: true, phase: "active", startAt: "2026-12-19T10:00", endAt: "2026-12-25T18:00" },
      now
    });
    assert.equal(activeExtend.canSave, true);
  });

  it("keeps inputs disabled when OFF, unlocks locally on toggle ON without saving, and saves on button click", async () => {
    const toggle = byId.get("toggle-vacation-mode");
    const startInput = byId.get("input-vacation-start");
    const endInput = byId.get("input-vacation-end");
    const saveBtn = byId.get("btn-vacation-save");

    assert.equal(toggle.checked, false);
    assert.equal(startInput.disabled, true);
    assert.equal(endInput.disabled, true);
    assert.equal(saveBtn.disabled, true);

    // Toggle ON enables date inputs without calling backend
    toggle.checked = true;
    await toggle.dispatch("change");
    assert.equal(fetchCalls.length, 0);
    assert.equal(startInput.disabled, false);
    assert.equal(endInput.disabled, false);
    assert.equal(saveBtn.disabled, true);

    // Toggle back OFF before saving cancels draft without calling backend
    toggle.checked = false;
    await toggle.dispatch("change");
    assert.equal(fetchCalls.length, 0);
    assert.equal(startInput.disabled, true);
    assert.equal(endInput.disabled, true);

    // Toggle ON again, enter valid future dates, click Save
    toggle.checked = true;
    await toggle.dispatch("change");
    startInput.value = "2099-05-01T09:00";
    await startInput.dispatch("input");
    endInput.value = "2099-05-10T18:30";
    await endInput.dispatch("input");
    assert.equal(saveBtn.disabled, false);

    nextResponse = {
      ok: true,
      enabled: true,
      startAt: "2099-05-01T09:00",
      endAt: "2099-05-10T18:30",
      startTriggered: false,
      phase: "scheduled"
    };
    await saveBtn.dispatch("click");
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/apartment/vacation-mode",
      method: "POST",
      body: { enabled: true, startAt: "2099-05-01T09:00", endAt: "2099-05-10T18:30" }
    });
    assert.deepEqual(callbackPayload, nextResponse);
    assert.equal(saveBtn.disabled, true, "Save disables once changes are persisted");
    assert.equal(
      byId.get("vacation-hint").textContent,
      "Scheduled 9 days 9 hours 30 minutes · Edit dates and click Save to update."
    );
  });

  it("formats scheduled vacation length in the saved hint", () => {
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-24T10:00"), "3 days");
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-21T10:05"), "5 minutes");
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-21T10:01"), "1 minute");
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-21T11:00"), "1 hour");
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-21T12:30"), "2 hours 30 minutes");
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-22T10:00"), "1 day");
    assert.equal(formatVacationDuration("2026-12-21T10:00", "2026-12-21T10:00"), "");
    assert.equal(formatVacationDuration("", "2026-12-24T10:00"), "");

    const now = new Date(2026, 11, 20, 10, 0, 0, 0);

    const threeDays = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-21T10:00",
      draftEnd: "2026-12-24T10:00",
      live: { enabled: true, phase: "scheduled", startAt: "2026-12-21T10:00", endAt: "2026-12-24T10:00" },
      now
    });
    assert.equal(threeDays.hint, "Scheduled 3 days · Edit dates and click Save to update.");

    const fiveMinutes = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-21T10:00",
      draftEnd: "2026-12-21T10:05",
      live: { enabled: true, phase: "scheduled", startAt: "2026-12-21T10:00", endAt: "2026-12-21T10:05" },
      now
    });
    assert.equal(fiveMinutes.hint, "Scheduled 5 minutes · Edit dates and click Save to update.");

    const missingDates = validateVacationDraft({
      draftEnabled: true,
      draftStart: "",
      draftEnd: "",
      live: { enabled: true, phase: "scheduled", startAt: "", endAt: "" },
      now
    });
    assert.equal(missingDates.hint, "Scheduled · Edit dates and click Save to update.");

    const activeThreeDays = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-19T10:00",
      draftEnd: "2026-12-22T10:00",
      live: { enabled: true, startTriggered: true, phase: "active", startAt: "2026-12-19T10:00", endAt: "2026-12-22T10:00" },
      now
    });
    assert.equal(activeThreeDays.hint, "Active 3 days · Adjust end date/time and click Save to update.");

    const activeFiveMinutes = validateVacationDraft({
      draftEnabled: true,
      draftStart: "2026-12-20T09:58",
      draftEnd: "2026-12-20T10:03",
      live: { enabled: true, startTriggered: true, phase: "active", startAt: "2026-12-20T09:58", endAt: "2026-12-20T10:03" },
      now
    });
    assert.equal(activeFiveMinutes.hint, "Active 5 minutes · Adjust end date/time and click Save to update.");

    const activeMissingDates = validateVacationDraft({
      draftEnabled: true,
      draftStart: "",
      draftEnd: "",
      live: { enabled: true, startTriggered: true, phase: "active", startAt: "", endAt: "" },
      now
    });
    assert.equal(activeMissingDates.hint, "Active · Adjust end date/time and click Save to update.");
  });

  it("locks start date when active and immediately posts disable on toggle OFF", async () => {
    const toggle = byId.get("toggle-vacation-mode");
    const startInput = byId.get("input-vacation-start");
    const endInput = byId.get("input-vacation-end");
    const saveBtn = byId.get("btn-vacation-save");

    currentState.apartment.vacationMode = {
      enabled: true,
      startAt: "2026-12-19T09:00",
      endAt: "2099-12-27T18:00",
      startTriggered: true,
      phase: "active"
    };
    renderSettings({}, {}, {}, currentState.apartment.vacationMode);

    assert.equal(toggle.checked, true);
    assert.equal(startInput.disabled, true, "Start input must be locked while active");
    assert.equal(endInput.disabled, false, "End input remains editable while active");
    assert.equal(saveBtn.disabled, true);
    assert.equal(
      byId.get("vacation-hint").textContent,
      `Active ${formatVacationDuration("2026-12-19T09:00", "2099-12-27T18:00")} · Adjust end date/time and click Save to update.`
    );

    // Failed toggle OFF reverts toggle back to ON
    failNextFetch = true;
    toggle.checked = false;
    await toggle.dispatch("change");
    assert.equal(fetchCalls.length, 1);
    assert.equal(toggle.checked, true);

    // Successful toggle OFF disables everything immediately
    nextResponse = {
      ok: true,
      enabled: false,
      startAt: "2026-12-19T09:00",
      endAt: "2099-12-27T18:00",
      startTriggered: false,
      phase: "off"
    };
    toggle.checked = false;
    await toggle.dispatch("change");
    assert.equal(fetchCalls.length, 2);
    assert.deepEqual(fetchCalls[1], {
      url: "/api/apartment/vacation-mode",
      method: "POST",
      body: { enabled: false }
    });
    assert.equal(toggle.checked, false);
    assert.equal(startInput.disabled, true);
    assert.equal(endInput.disabled, true);
    assert.equal(saveBtn.disabled, true);
  });

  it("shows Home view Vacation mode banner only when active", () => {
    const container = byId.get("home-alert-banners");
    const banner = byId.get("banner-vacation-mode");

    assert.equal(formatVacationBanner({ enabled: false, phase: "off" }).show, false);
    assert.equal(formatVacationBanner({ enabled: true, phase: "scheduled", startTriggered: false }).show, false);
    assert.equal(formatVacationBanner({ enabled: true, phase: "active", startTriggered: true, endAt: "2026-12-27T18:00" }).show, true);

    renderApartment({ vacationMode: { enabled: false, phase: "off" } }, { connected: true }, "demo");
    assert.equal(banner.classList.contains("hidden"), true);

    renderApartment({ vacationMode: { enabled: true, phase: "scheduled", startTriggered: false } }, { connected: true }, "live");
    assert.equal(banner.classList.contains("hidden"), true);
    assert.equal(container.classList.contains("hidden"), true);

    renderApartment(
      { vacationMode: { enabled: true, phase: "active", startTriggered: true, endAt: "2026-12-27T18:00" } },
      { connected: true },
      "live"
    );
    assert.equal(banner.classList.contains("hidden"), false);
    assert.equal(container.classList.contains("hidden"), false);
  });

  it("never overwrites focused datetime-local inputs during partial typing or SSE ticks", async () => {
    const toggle = byId.get("toggle-vacation-mode");
    const startInput = byId.get("input-vacation-start");

    toggle.checked = true;
    await toggle.dispatch("change");

    let valueWrites = 0;
    let minWrites = 0;
    let backingVal = startInput.value;
    let backingMin = startInput.min;
    Object.defineProperty(startInput, "value", {
      configurable: true,
      get() { return backingVal; },
      set(v) { valueWrites++; backingVal = v; }
    });
    Object.defineProperty(startInput, "min", {
      configurable: true,
      get() { return backingMin; },
      set(v) { minWrites++; backingMin = v; }
    });

    globalThis.document.activeElement = startInput;
    try {
      // Simulate partial picker input where browser still reports value === ""
      backingVal = "";
      await startInput.dispatch("input");
      assert.equal(valueWrites, 0, "Partial input event must not write back to input.value");
      assert.equal(minWrites, 0, "Partial input event must not mutate input.min");

      // Simulate an incoming SSE state render while picker is open/focused
      renderSettings({}, {}, {}, currentState.apartment.vacationMode);
      assert.equal(valueWrites, 0, "SSE render must not overwrite focused input.value");
      assert.equal(minWrites, 0, "SSE render must not mutate focused input.min");
    } finally {
      globalThis.document.activeElement = null;
      delete startInput.value;
      delete startInput.min;
      startInput.value = "";
      startInput.min = "";
    }
  });

  it("refreshes only past previous dates to now+5min / start+1h without triggering errors", () => {
    const now = new Date(2026, 11, 20, 10, 0, 30, 0);

    // Empty previous dates stay empty
    assert.deepEqual(
      refreshPastVacationDraftDates({ draftStart: "", draftEnd: "", now }),
      { draftStart: "", draftEnd: "" }
    );

    // Both dates in the past -> start = now + 5m, end = start + 1h
    const bothPast = refreshPastVacationDraftDates({
      draftStart: "2026-12-10T09:00",
      draftEnd: "2026-12-15T18:00",
      now
    });
    assert.deepEqual(bothPast, {
      draftStart: "2026-12-20T10:05",
      draftEnd: "2026-12-20T11:05"
    });
    const checkBothPast = validateVacationDraft({
      draftEnabled: true,
      draftStart: bothPast.draftStart,
      draftEnd: bothPast.draftEnd,
      live: { enabled: false, startAt: "2026-12-10T09:00", endAt: "2026-12-15T18:00" },
      now
    });
    assert.equal(checkBothPast.isError, false);
    assert.equal(checkBothPast.canSave, true);

    // Start in the past, end far in the future -> only start bumps to now + 5m
    assert.deepEqual(
      refreshPastVacationDraftDates({
        draftStart: "2026-12-19T09:00",
        draftEnd: "2026-12-27T18:00",
        now
      }),
      {
        draftStart: "2026-12-20T10:05",
        draftEnd: "2026-12-27T18:00"
      }
    );

    // Start in the past, end barely in the future (<= now + 5m) -> end also bumps to start + 1h
    assert.deepEqual(
      refreshPastVacationDraftDates({
        draftStart: "2026-12-20T09:00",
        draftEnd: "2026-12-20T10:03",
        now
      }),
      {
        draftStart: "2026-12-20T10:05",
        draftEnd: "2026-12-20T11:05"
      }
    );

    // Both dates already in the future -> preserved untouched
    assert.deepEqual(
      refreshPastVacationDraftDates({
        draftStart: "2026-12-24T09:00",
        draftEnd: "2026-12-28T18:00",
        now
      }),
      {
        draftStart: "2026-12-24T09:00",
        draftEnd: "2026-12-28T18:00"
      }
    );
  });

  it("updates past previous dates on toggle ON in the UI and preserves already-future dates", async () => {
    const toggle = byId.get("toggle-vacation-mode");
    const startInput = byId.get("input-vacation-start");
    const endInput = byId.get("input-vacation-end");
    const saveBtn = byId.get("btn-vacation-save");
    const hintEl = byId.get("vacation-hint");

    // 1. Previous dates in the past
    currentState.apartment.vacationMode = {
      enabled: false,
      startAt: "2020-01-01T09:00",
      endAt: "2020-01-05T18:00",
      startTriggered: false,
      phase: "off"
    };
    renderSettings({}, {}, {}, currentState.apartment.vacationMode);
    assert.equal(startInput.value, "2020-01-01T09:00");
    assert.equal(endInput.value, "2020-01-05T18:00");

    const beforeMs = Date.now();
    toggle.checked = true;
    await toggle.dispatch("change");
    const afterMs = Date.now();

    assert.equal(fetchCalls.length, 0);
    const startMs = parseLocalDateTimeInput(startInput.value);
    const endMs = parseLocalDateTimeInput(endInput.value);
    assert.ok(startMs > beforeMs, "Refreshed start should be in the future");
    assert.ok(startMs <= afterMs + 5 * 60_000, "Refreshed start should be around now + 5 min");
    assert.equal(endMs - startMs, 60 * 60_000, "Refreshed end should be 1 hour after start");
    assert.equal(hintEl.classList.contains("vacation-hint-err"), false, "No validation error on toggle ON");
    assert.equal(saveBtn.disabled, false, "Save should be enabled with refreshed dates");

    // Toggling OFF before saving reverts to live stored dates without calling backend
    toggle.checked = false;
    await toggle.dispatch("change");
    assert.equal(fetchCalls.length, 0);
    assert.equal(startInput.value, "2020-01-01T09:00");
    assert.equal(endInput.value, "2020-01-05T18:00");

    // 2. Previous dates still in the future -> preserved on toggle ON
    currentState.apartment.vacationMode = {
      enabled: false,
      startAt: "2099-06-01T09:00",
      endAt: "2099-06-10T18:00",
      startTriggered: false,
      phase: "off"
    };
    renderSettings({}, {}, {}, currentState.apartment.vacationMode);

    toggle.checked = true;
    await toggle.dispatch("change");
    assert.equal(fetchCalls.length, 0);
    assert.equal(startInput.value, "2099-06-01T09:00");
    assert.equal(endInput.value, "2099-06-10T18:00");
    assert.equal(hintEl.classList.contains("vacation-hint-err"), false);
    assert.equal(saveBtn.disabled, false);
  });

  it("does not swallow live phase transitions arriving during an in-flight save", async () => {
    const startInput = byId.get("input-vacation-start");
    const endInput = byId.get("input-vacation-end");
    const saveBtn = byId.get("btn-vacation-save");

    // Start in scheduled phase
    currentState.apartment.vacationMode = {
      enabled: true,
      startAt: "2099-07-01T10:00",
      endAt: "2099-07-05T18:00",
      startTriggered: false,
      phase: "scheduled"
    };
    renderSettings({}, {}, {}, currentState.apartment.vacationMode);

    // User edits draft start & end and clicks Save
    startInput.value = "2099-07-02T10:00";
    await startInput.dispatch("input");
    endInput.value = "2099-07-06T18:00";
    await endInput.dispatch("input");

    // Intercept fetch with a deferred failure so we can deliver an SSE phase transition mid-flight
    const prevFetch = globalThis.fetch;
    let rejectOrFinish;
    globalThis.fetch = (url, opts = {}) => {
      fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
      return new Promise((resolve) => {
        rejectOrFinish = () => resolve({
          ok: false,
          status: 502,
          async json() { return { error: "Transient error" }; }
        });
      });
    };

    try {
      const savePromise = saveBtn.dispatch("click");
      assert.equal(saveBtn.disabled, true);

      // While save is in flight, live state transitions from scheduled -> active via SSE
      currentState.apartment.vacationMode = {
        enabled: true,
        startAt: "2099-07-01T10:00",
        endAt: "2099-07-05T18:00",
        startTriggered: true,
        phase: "active"
      };
      renderSettings({}, {}, {}, currentState.apartment.vacationMode);

      // Finish the in-flight save with failure -> finally reconciles the active phase transition
      rejectOrFinish();
      await savePromise;

      assert.equal(startInput.disabled, true, "Start input must lock once active phase transition is reconciled");
      assert.equal(startInput.value, "2099-07-01T10:00", "Draft start must reconcile to live active startAt");
      assert.equal(endInput.value, "2099-07-06T18:00", "User draft end must remain preserved for retry");
    } finally {
      globalThis.fetch = prevFetch;
    }
  });
});
