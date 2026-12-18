import { describe, it, beforeEach } from "node:test";
import assert from "node:assert/strict";

function createClassList(initial = "") {
  const set = new Set(initial.split(/\s+/).filter(Boolean));
  return {
    add(...cls) { cls.forEach((c) => set.add(c)); },
    remove(...cls) { cls.forEach((c) => set.delete(c)); },
    contains(c) { return set.has(c); }
  };
}

function createFakeElement(tagName, { attrs = {}, rect = { left: 100, top: 200, width: 60, height: 20, bottom: 220 } } = {}) {
  const attrMap = new Map(Object.entries(attrs));
  let _className = "";
  const classList = createClassList();
  const el = {
    tagName: tagName.toUpperCase(),
    nodeType: 1,
    isConnected: true,
    textContent: "",
    style: {},
    blurred: false,
    classList,
    get className() { return _className; },
    set className(val) {
      _className = String(val);
      const next = _className.split(/\s+/).filter(Boolean);
      for (const existing of ["floating-tooltip", "hidden"]) classList.remove(existing);
      next.forEach((c) => classList.add(c));
    },
    setAttribute(k, v) { attrMap.set(k, String(v)); },
    getAttribute(k) { return attrMap.has(k) ? attrMap.get(k) : null; },
    getBoundingClientRect() { return rect; },
    contains(other) { return other === el; },
    blur() { el.blurred = true; },
    closest(selector) {
      if (selector === "[data-tooltip]") {
        return attrMap.has("data-tooltip") ? el : null;
      }
      if (selector.includes("button")) {
        const tags = selector.split(",").map((s) => s.trim().toUpperCase());
        return tags.includes(el.tagName) ? el : null;
      }
      return null;
    }
  };
  return el;
}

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
      const ev = {
        defaultPrevented: false,
        preventDefault() { this.defaultPrevented = true; },
        ...event
      };
      for (const entry of list) {
        entry.fn(ev);
      }
      return ev;
    }
  };
}

let createdTooltipEl = null;
const fakeDoc = {
  ...createFakeTarget(),
  activeElement: null,
  body: {
    appendChild(el) { createdTooltipEl = el; }
  },
  createElement(tag) {
    return createFakeElement(tag, { rect: { left: 0, top: 0, width: 120, height: 48, bottom: 48 } });
  }
};
const fakeWin = {
  ...createFakeTarget(),
  innerWidth: 390
};

globalThis.document = fakeDoc;
globalThis.window = fakeWin;

const { initFloatingTooltips } = await import("../../main/resources/static/js/core/tooltips.js");
initFloatingTooltips({ longPressMs: 30 });

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

describe("floating tooltips on mobile and desktop", () => {
  let minutesEl;
  let costEl;
  let disabledBtn;
  let outsideEl;

  beforeEach(() => {
    fakeDoc.dispatch("keydown", { key: "Escape" });
    fakeDoc.activeElement = null;
    minutesEl = createFakeElement("span", {
      attrs: { "data-tooltip": "2026-11: 1420 min\n2026-10: 1180 min\n2026-09: 610 min" }
    });
    costEl = createFakeElement("span", {
      attrs: { "data-tooltip": "2026-11: 1.74 €\n2026-10: 1.45 €\n2026-09: 0.75 €" }
    });
    disabledBtn = createFakeElement("button", {
      attrs: { "data-tooltip": "Cooling disabled:\n• Outdoor temp too low" }
    });
    outsideEl = createFakeElement("div");
  });

  it("opens tooltip on mobile tap and keeps it open despite touch pointerout", () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 1, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 1, target: minutesEl, clientX: 121, clientY: 210 });
    fakeDoc.dispatch("pointerout", { pointerType: "touch", pointerId: 1, target: minutesEl, relatedTarget: null });

    assert.equal(createdTooltipEl.classList.contains("hidden"), false);
    assert.equal(createdTooltipEl.textContent, "2026-11: 1420 min\n2026-10: 1180 min\n2026-09: 610 min");
  });

  it("toggles tooltip closed on second mobile tap and suppresses synthetic focusin", () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 1, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 1, target: minutesEl, clientX: 120, clientY: 210 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);

    fakeDoc.activeElement = minutesEl;
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 2, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 2, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("focusin", { target: minutesEl });

    assert.equal(createdTooltipEl.classList.contains("hidden"), true);
    assert.equal(minutesEl.blurred, true);
  });

  it("switches tooltip when tapping another tooltip value and dismisses when tapping outside", () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 1, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 1, target: minutesEl, clientX: 120, clientY: 210 });
    assert.equal(createdTooltipEl.textContent, "2026-11: 1420 min\n2026-10: 1180 min\n2026-09: 610 min");

    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 2, target: costEl, clientX: 120, clientY: 240 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 2, target: costEl, clientX: 120, clientY: 240 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);
    assert.equal(createdTooltipEl.textContent, "2026-11: 1.74 €\n2026-10: 1.45 €\n2026-09: 0.75 €");

    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 3, target: outsideEl, clientX: 20, clientY: 20 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);
  });

  it("opens tooltip on mobile long press while held, prevents contextmenu, and stays open on release", async () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 10, target: costEl, clientX: 120, clientY: 240 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);

    await sleep(50);
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);
    assert.equal(createdTooltipEl.textContent, "2026-11: 1.74 €\n2026-10: 1.45 €\n2026-09: 0.75 €");

    const ctxEv = fakeDoc.dispatch("contextmenu", { target: costEl });
    assert.equal(ctxEv.defaultPrevented, true);

    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 10, target: costEl, clientX: 120, clientY: 240 });
    fakeDoc.dispatch("pointerout", { pointerType: "touch", pointerId: 10, target: costEl, relatedTarget: null });
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);
  });

  it("cancels pending long press and does not open tooltip when dragging to scroll", async () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 11, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("pointermove", { pointerType: "touch", pointerId: 11, target: minutesEl, clientX: 120, clientY: 240 });

    await sleep(50);
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);

    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 11, target: minutesEl, clientX: 120, clientY: 240 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);
  });

  it("hides tooltip on scroll", () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 12, target: minutesEl, clientX: 120, clientY: 210 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 12, target: minutesEl, clientX: 120, clientY: 210 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);

    fakeWin.dispatch("scroll", {});
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);
  });

  it("does not hijack mobile taps on interactive buttons with data-tooltip", () => {
    fakeDoc.dispatch("pointerdown", { pointerType: "touch", pointerId: 13, target: disabledBtn, clientX: 80, clientY: 80 });
    fakeDoc.dispatch("pointerup", { pointerType: "touch", pointerId: 13, target: disabledBtn, clientX: 80, clientY: 80 });
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);
  });

  it("preserves desktop mouse hover behavior on both spans and buttons", () => {
    fakeDoc.dispatch("pointerover", { pointerType: "mouse", target: minutesEl });
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);
    fakeDoc.dispatch("pointerout", { pointerType: "mouse", target: minutesEl, relatedTarget: outsideEl });
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);

    fakeDoc.dispatch("pointerover", { pointerType: "mouse", target: disabledBtn });
    assert.equal(createdTooltipEl.classList.contains("hidden"), false);
    fakeDoc.dispatch("pointerout", { pointerType: "mouse", target: disabledBtn, relatedTarget: outsideEl });
    assert.equal(createdTooltipEl.classList.contains("hidden"), true);
  });
});
