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
  ["toggle-fireplace-auto", createFakeEl("input")],
  ["toast-container", createFakeEl("div")]
]);

globalThis.document = {
  getElementById(id) { return byId.get(id) || null; },
  createElement(tag) { return createFakeEl(tag); },
  querySelector() { return null; }
};

const realFetch = globalThis.fetch;
let fetchCalls = [];
let nextResponse = { ok: true, enabled: false };
let failNextFetch = false;
globalThis.fetch = async (url, opts = {}) => {
  fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
  if (failNextFetch) {
    failNextFetch = false;
    return {
      ok: false,
      status: 500,
      async json() { return { error: "Internal error" }; }
    };
  }
  return {
    ok: true,
    status: 200,
    async json() { return nextResponse; }
  };
};

let currentState = {
  apartment: { fireplaceAuto: { enabled: true } },
  connections: { vallox: {} }
};
let callbackPayload = null;
const { createStore } = await import("../../main/resources/static/js/core/store.js");
const { initSettings, renderSettings } = await import("../../main/resources/static/js/settings/settings.js");
const store = createStore(currentState);
store.subscribe(["apartment"], (nextState) => {
  currentState = nextState;
  callbackPayload = nextState.apartment?.fireplaceAuto ?? null;
});
initSettings(store);

describe("Settings Automatic Fireplace mode toggle", () => {
  beforeEach(() => {
    fetchCalls = [];
    failNextFetch = false;
    currentState = {
      apartment: { fireplaceAuto: { enabled: true } },
      connections: { vallox: {} }
    };
    store.setState(currentState);
    callbackPayload = null;
    renderSettings({}, {}, currentState.apartment.fireplaceAuto);
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("syncs toggle checked state without status pills", () => {
    const toggle = byId.get("toggle-fireplace-auto");

    assert.equal(toggle.checked, true);

    renderSettings({}, {}, { enabled: false });
    assert.equal(toggle.checked, false);
  });

  it("posts /api/apartment/fireplace-auto when toggled off and on", async () => {
    const toggle = byId.get("toggle-fireplace-auto");

    nextResponse = { ok: true, enabled: false };
    toggle.checked = false;
    await toggle.dispatch("change");

    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/apartment/fireplace-auto",
      method: "POST",
      body: { enabled: false }
    });
    assert.deepEqual(callbackPayload, nextResponse);
    assert.equal(toggle.checked, false);
    assert.equal(toggle.disabled, false);

    nextResponse = { ok: true, enabled: true };
    toggle.checked = true;
    await toggle.dispatch("change");

    assert.equal(fetchCalls.length, 2);
    assert.deepEqual(fetchCalls[1], {
      url: "/api/apartment/fireplace-auto",
      method: "POST",
      body: { enabled: true }
    });
    assert.equal(toggle.checked, true);
  });

  it("reverts toggle state if saving fails", async () => {
    const toggle = byId.get("toggle-fireplace-auto");

    failNextFetch = true;
    toggle.checked = false;
    await toggle.dispatch("change");

    assert.equal(fetchCalls.length, 1);
    assert.equal(callbackPayload, null);
    assert.equal(toggle.checked, true);
    assert.equal(toggle.disabled, false);
  });
});
