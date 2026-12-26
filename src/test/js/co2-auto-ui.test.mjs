import { describe, it, beforeEach, after } from "node:test";
import assert from "node:assert/strict";

function createClassList() {
  const set = new Set();
  return {
    toggle(c, force) {
      if (force === undefined) {
        if (set.has(c)) { set.delete(c); return false; }
        set.add(c); return true;
      }
      if (force) set.add(c); else set.delete(c);
      return Boolean(force);
    },
    contains(c) { return set.has(c); }
  };
}

function createFakeEl(tagName = "div") {
  const listeners = new Map();
  const attrs = new Map();
  let _className = "";
  const el = {
    tagName: tagName.toUpperCase(),
    checked: false,
    disabled: false,
    textContent: "",
    children: [],
    classList: createClassList(),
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
  ["toggle-co2-auto", createFakeEl("input")],
  ["switch-co2-auto", createFakeEl("label")],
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
const { createStore } = await import("../../main/resources/static/js/core/store.js");
const { initSettings, renderSettings } = await import("../../main/resources/static/js/settings/settings.js");
const store = createStore(currentState);
store.subscribe(["apartment"], (nextState) => {
  currentState = nextState;
  callbackPayload = nextState.apartment?.co2Auto ?? null;
});
initSettings(store);

describe("Settings Automatic CO2 Mode Control toggle", () => {
  beforeEach(() => {
    fetchCalls = [];
    currentState = { apartment: { co2Auto: { enabled: false, paused: false } }, connections: { vallox: {} } };
    store.setState(currentState);
    callbackPayload = null;
    renderSettings({}, currentState.apartment.co2Auto);
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("syncs toggle checked and paused state without status pills", () => {
    const toggle = byId.get("toggle-co2-auto");
    const sw = byId.get("switch-co2-auto");

    assert.equal(toggle.checked, false);
    assert.equal(sw.classList.contains("is-paused"), false);
    assert.equal(sw.getAttribute("title"), null);

    renderSettings({}, { enabled: true, paused: false, pillLabel: "Auto" });
    assert.equal(toggle.checked, true);
    assert.equal(sw.classList.contains("is-paused"), false);
    assert.equal(sw.getAttribute("title"), null);

    renderSettings({}, { enabled: true, paused: true, pauseReason: "manual", pillLabel: "Auto (Paused)" });
    assert.equal(toggle.checked, true);
    assert.equal(sw.classList.contains("is-paused"), true);
    assert.equal(sw.getAttribute("title"), "Auto (Paused)");
  });

  it("posts /api/apartment/co2-auto when toggled on and off", async () => {
    const toggle = byId.get("toggle-co2-auto");
    const sw = byId.get("switch-co2-auto");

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
    assert.equal(toggle.checked, true);
    assert.equal(sw.classList.contains("is-paused"), false);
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
    assert.equal(toggle.checked, false);
  });
});
