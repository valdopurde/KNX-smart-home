import { describe, it, beforeEach, after } from "node:test";
import assert from "node:assert/strict";

function createFakeEl(tagName = "div") {
  const listeners = new Map();
  let _className = "";
  const el = {
    tagName: tagName.toUpperCase(),
    checked: false,
    disabled: false,
    textContent: "",
    children: [],
    get className() { return _className; },
    set className(v) { _className = String(v); },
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
  ["toggle-co2-auto", createFakeEl("input")],
  ["settings-co2-auto-pill", createFakeEl("span")],
  ["toast-container", createFakeEl("div")]
]);

globalThis.document = {
  getElementById(id) { return byId.get(id) || null; },
  createElement(tag) { return createFakeEl(tag); },
  querySelector() { return null; }
};

const realFetch = globalThis.fetch;
let fetchCalls = [];
let nextResponse = { ok: true, enabled: true, paused: false, pillLabel: "Auto" };
globalThis.fetch = async (url, opts = {}) => {
  fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
  return {
    ok: true,
    status: 200,
    async json() { return nextResponse; }
  };
};

let currentState = { apartment: { co2Auto: { enabled: false, paused: false } }, connections: { vallox: {} } };
let callbackPayload = null;
const { initSettings, renderSettings } = await import("../../main/resources/static/js/settings.js");
initSettings(() => currentState, null, (res) => {
  callbackPayload = res;
  currentState = {
    ...currentState,
    apartment: { ...currentState.apartment, co2Auto: res }
  };
});

describe("Settings Automatic CO2 Mode Control toggle", () => {
  beforeEach(() => {
    fetchCalls = [];
    callbackPayload = null;
    currentState = { apartment: { co2Auto: { enabled: false, paused: false } }, connections: { vallox: {} } };
    renderSettings({}, currentState.apartment.co2Auto);
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("renders Off, Auto, and Auto (Paused) pill states and syncs toggle", () => {
    const toggle = byId.get("toggle-co2-auto");
    const pill = byId.get("settings-co2-auto-pill");

    assert.equal(toggle.checked, false);
    assert.equal(pill.textContent, "Off");
    assert.equal(pill.className, "pill pill-muted");

    renderSettings({}, { enabled: true, paused: false, pillLabel: "Auto" });
    assert.equal(toggle.checked, true);
    assert.equal(pill.textContent, "Auto");
    assert.equal(pill.className, "pill pill-auto");

    renderSettings({}, { enabled: true, paused: true, pauseReason: "manual", pillLabel: "Auto (Paused)" });
    assert.equal(toggle.checked, true);
    assert.equal(pill.textContent, "Auto (Paused)");
    assert.equal(pill.className, "pill pill-auto pill-auto-paused");
  });

  it("posts /api/apartment/co2-auto when toggled on and off", async () => {
    const toggle = byId.get("toggle-co2-auto");
    const pill = byId.get("settings-co2-auto-pill");

    nextResponse = { ok: true, enabled: true, paused: false, pillLabel: "Auto" };
    toggle.checked = true;
    await toggle.dispatch("change");

    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/apartment/co2-auto",
      method: "POST",
      body: { enabled: true }
    });
    assert.deepEqual(callbackPayload, nextResponse);
    assert.equal(pill.textContent, "Auto");
    assert.equal(toggle.disabled, false);

    nextResponse = { ok: true, enabled: false, paused: false, pillLabel: null };
    toggle.checked = false;
    await toggle.dispatch("change");

    assert.equal(fetchCalls.length, 2);
    assert.deepEqual(fetchCalls[1], {
      url: "/api/apartment/co2-auto",
      method: "POST",
      body: { enabled: false }
    });
    assert.equal(pill.textContent, "Off");
  });
});
