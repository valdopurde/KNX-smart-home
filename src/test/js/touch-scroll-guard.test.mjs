import { describe, it, beforeEach, after } from "node:test";
import assert from "node:assert/strict";

function createFakeTarget() {
  const listeners = new Map();
  return {
    addEventListener(type, fn, opts) {
      const capture = typeof opts === "boolean" ? opts : Boolean(opts?.capture);
      const list = listeners.get(type) || [];
      list.push({ fn, capture });
      listeners.set(type, list);
    },
    dispatch(type, event = {}) {
      const list = listeners.get(type) || [];
      let stopped = false;
      const ev = {
        defaultPrevented: false,
        preventDefault() { this.defaultPrevented = true; },
        stopImmediatePropagation() { stopped = true; },
        ...event
      };
      for (const entry of list) {
        if (stopped) break;
        entry.fn(ev);
      }
      return { ev, stopped };
    }
  };
}

const fakeDoc = createFakeTarget();
const fakeWin = createFakeTarget();
globalThis.document = fakeDoc;
globalThis.window = fakeWin;

const realDateNow = Date.now;
let fakeNow = 10_000;
Date.now = () => fakeNow;

const { initTouchScrollGuard } = await import("../../main/resources/static/js/core/touch-guard.js");
initTouchScrollGuard();

describe("global touch-scroll click guard", () => {
  beforeEach(() => {
    // Advance clock past the 280ms cooldown and reset pointer session between tests
    fakeNow += 1_000;
    fakeDoc.dispatch("pointerdown", { pointerType: "mouse" });
  });

  after(() => {
    Date.now = realDateNow;
  });
  it("allows clean stationary touch taps", () => {
    fakeDoc.dispatch("touchstart", { touches: [{ clientX: 100, clientY: 200 }] });
    fakeDoc.dispatch("touchmove", { touches: [{ clientX: 103, clientY: 202 }] });
    fakeDoc.dispatch("touchend", { touches: [] });

    const { ev, stopped } = fakeDoc.dispatch("click", {});
    assert.equal(ev.defaultPrevented, false);
    assert.equal(stopped, false);
  });

  it("blocks clicks after a touch drag (> 10px)", () => {
    fakeDoc.dispatch("touchstart", { touches: [{ clientX: 100, clientY: 200 }] });
    fakeDoc.dispatch("touchmove", { touches: [{ clientX: 100, clientY: 245 }] });
    fakeDoc.dispatch("touchend", { touches: [] });

    const { ev, stopped } = fakeDoc.dispatch("click", {});
    assert.equal(ev.defaultPrevented, true);
    assert.equal(stopped, true);
  });

  it("blocks clicks immediately after touch-driven scroll", () => {
    fakeDoc.dispatch("touchstart", { touches: [{ clientX: 50, clientY: 50 }] });
    fakeWin.dispatch("scroll", {});
    fakeDoc.dispatch("touchstart", { touches: [{ clientX: 50, clientY: 50 }] });
    fakeDoc.dispatch("touchend", { touches: [] });

    const { ev, stopped } = fakeDoc.dispatch("click", {});
    assert.equal(ev.defaultPrevented, true);
    assert.equal(stopped, true);
  });

  it("never blocks desktop mouse clicks even right after scroll", () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "mouse" });
    fakeWin.dispatch("scroll", {});

    const { ev, stopped } = fakeDoc.dispatch("click", {});
    assert.equal(ev.defaultPrevented, false);
    assert.equal(stopped, false);
  });

  it("never blocks keyboard-activated clicks (detail === 0) after a touch drag", () => {
    fakeDoc.dispatch("touchstart", { touches: [{ clientX: 100, clientY: 200 }] });
    fakeDoc.dispatch("touchmove", { touches: [{ clientX: 100, clientY: 260 }] });
    fakeDoc.dispatch("touchend", { touches: [] });

    const { ev, stopped } = fakeDoc.dispatch("click", { detail: 0 });
    assert.equal(ev.defaultPrevented, false);
    assert.equal(stopped, false);
  });
});
