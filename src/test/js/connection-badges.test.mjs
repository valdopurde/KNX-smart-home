import { describe, it, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { renderConnectionBadges } from "../../main/ts/core/dom.ts";

function createClassList(initial = "") {
  const set = new Set(initial.split(/\s+/).filter(Boolean));
  return {
    add(...cls) { cls.forEach((c) => set.add(c)); },
    remove(...cls) { cls.forEach((c) => set.delete(c)); },
    toggle(c, force) {
      if (force === undefined) {
        if (set.has(c)) {
          set.delete(c);
          return false;
        }
        set.add(c);
        return true;
      }
      if (force) {
        set.add(c);
        return true;
      }
      set.delete(c);
      return false;
    },
    contains(c) { return set.has(c); }
  };
}

function createFakeBadge(id, { withVal = true, withDot = false } = {}) {
  const attrs = new Map();
  const valEl = withVal ? { textContent: "—" } : null;
  const dotEl = withDot ? { className: "dot" } : null;
  const el = {
    id,
    className: "",
    title: "",
    textContent: "",
    dataset: {},
    classList: createClassList(),
    setAttribute(k, v) { attrs.set(k, String(v)); },
    getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
    removeAttribute(k) { attrs.delete(k); },
    querySelector(sel) {
      if (sel === ".conn-val") return valEl;
      if (sel === ".dot") return dotEl;
      return null;
    },
    appendChild() {},
    _valEl: valEl
  };
  return el;
}

describe("Top-level connection status badges", () => {
  let els;

  beforeEach(() => {
    els = {
      "conn-status-group": createFakeBadge("conn-status-group", { withVal: false }),
      "badge-baos": createFakeBadge("badge-baos"),
      "badge-knx": createFakeBadge("badge-knx"),
      "badge-vallox": createFakeBadge("badge-vallox"),
      "badge-shelly": createFakeBadge("badge-shelly"),
      "badge-conn-mobile": createFakeBadge("badge-conn-mobile", { withVal: false, withDot: true })
    };
    els["conn-status-group"].classList.add("conn-status-group", "conn-all-ok");
    globalThis.document = {
      getElementById(id) { return els[id] || null; }
    };
  });

  it("collapses desktop status group into the green dot box when all four services are OK", () => {
    renderConnectionBadges({ baosOk: true, knxOk: true, valloxOk: true, shellyOk: true });

    const group = els["conn-status-group"];
    assert.equal(group.classList.contains("conn-all-ok"), true);
    assert.equal(group.getAttribute("tabindex"), "0");
    assert.equal(
      group.getAttribute("aria-label"),
      "BAOS: OK · KNX: OK · Vallox: OK · Shelly: OK"
    );

    for (const id of ["badge-baos", "badge-knx", "badge-vallox", "badge-shelly"]) {
      assert.equal(els[id].className, "pill pill-ok conn-pill-desktop");
      assert.equal(els[id]._valEl.textContent, "OK");
    }
    assert.equal(els["badge-conn-mobile"].className, "pill pill-ok conn-dot-mobile");
    assert.equal(els["badge-conn-mobile"].title, "BAOS: OK · KNX: OK · Vallox: OK · Shelly: OK");
  });

  for (const [key, badgeId, offlineName] of [
    ["baosOk", "badge-baos", "BAOS: Offline"],
    ["knxOk", "badge-knx", "KNX: Offline"],
    ["valloxOk", "badge-vallox", "Vallox: Offline"],
    ["shellyOk", "badge-shelly", "Shelly: Offline"]
  ]) {
    it(`expands all separate statuses when ${key} is false`, () => {
      const statuses = { baosOk: true, knxOk: true, valloxOk: true, shellyOk: true, [key]: false };
      renderConnectionBadges(statuses);

      const group = els["conn-status-group"];
      assert.equal(group.classList.contains("conn-all-ok"), false);
      assert.equal(group.getAttribute("tabindex"), null);
      assert.equal(group.getAttribute("aria-label"), null);

      assert.equal(els[badgeId].className, "pill pill-err conn-pill-desktop");
      assert.equal(els[badgeId]._valEl.textContent, "ERR");
      assert.equal(els["badge-conn-mobile"].className, "pill pill-err conn-dot-mobile");
      assert.ok(els["badge-conn-mobile"].title.includes(offlineName));
    });
  }

  it("transitions cleanly between collapsed all-OK and expanded error states", () => {
    renderConnectionBadges({ baosOk: true, knxOk: true, valloxOk: true, shellyOk: true });
    assert.equal(els["conn-status-group"].classList.contains("conn-all-ok"), true);

    renderConnectionBadges({ baosOk: true, knxOk: true, valloxOk: false, shellyOk: true });
    assert.equal(els["conn-status-group"].classList.contains("conn-all-ok"), false);
    assert.equal(els["badge-vallox"]._valEl.textContent, "ERR");
    assert.equal(els["badge-conn-mobile"].className, "pill pill-err conn-dot-mobile");

    renderConnectionBadges({ baosOk: true, knxOk: true, valloxOk: true, shellyOk: true });
    assert.equal(els["conn-status-group"].classList.contains("conn-all-ok"), true);
    assert.equal(els["badge-vallox"]._valEl.textContent, "OK");
    assert.equal(els["badge-conn-mobile"].className, "pill pill-ok conn-dot-mobile");
  });

  it("defines desktop slide collapse/hover rules and keeps mobile locked to the dot box in HTML/CSS", () => {
    const html = readFileSync(new URL("../../main/resources/static/index.html", import.meta.url), "utf8");
    const css = readFileSync(new URL("../../main/resources/static/css/components.css", import.meta.url), "utf8");

    const groupMatch = html.match(/<div id="conn-status-group" class="([^"]*)"[^>]*>([\s\S]*?)<\/div>/);
    assert.ok(groupMatch, "index.html must wrap status badges in #conn-status-group");
    assert.ok(groupMatch[1].split(/\s+/).includes("conn-all-ok"), "#conn-status-group must default to conn-all-ok so refresh loads as dot without animating");
    assert.ok(groupMatch[2].includes('class="conn-pills-track"'), "#conn-status-group must contain .conn-pills-track");
    assert.ok(groupMatch[2].includes('class="conn-pills-list"'), "#conn-status-group must contain .conn-pills-list");
    for (const id of ["badge-baos", "badge-knx", "badge-vallox", "badge-shelly", "badge-conn-mobile"]) {
      assert.ok(groupMatch[2].includes(`id="${id}"`), `#conn-status-group must contain #${id}`);
    }

    assert.match(css, /\.conn-pills-track\s*\{[\s\S]*?justify-content:\s*flex-end;/);
    assert.match(css, /\.conn-pills-list\s*\{[\s\S]*?flex-shrink:\s*0;/);
    assert.match(css, /\.conn-status-group\.conn-all-ok\s+\.conn-pills-track\s*\{[\s\S]*?max-width:\s*0;[\s\S]*?transition:/);
    assert.match(css, /\.conn-status-group\.conn-all-ok\s+\.pill\.conn-dot-mobile\s*\{[\s\S]*?width:\s*30px;[\s\S]*?opacity:\s*1;/);
    assert.match(css, /\.conn-status-group\.conn-all-ok:hover\s+\.conn-pills-track[\s\S]*?max-width:\s*19rem;[\s\S]*?opacity:\s*1;/);
    assert.match(css, /\.conn-status-group\.conn-all-ok:hover\s+\.pill\.conn-dot-mobile[\s\S]*?width:\s*0;[\s\S]*?opacity:\s*0;/);
    assert.doesNotMatch(css, /@media\s*\(hover:\s*none\),\s*\(pointer:\s*coarse\)/);
    assert.match(css, /@media\s*\(prefers-reduced-motion:\s*reduce\)/);

    const mobileBlock = css.slice(css.indexOf("@media (max-width: 640px)"));
    assert.match(mobileBlock, /\.conn-status-group\s*\{[\s\S]*?pointer-events:\s*none;/);
    assert.match(mobileBlock, /\.conn-status-group\.conn-all-ok:hover\s+\.conn-pills-track[\s\S]*?display:\s*none;/);
    assert.match(mobileBlock, /\.conn-status-group\.conn-all-ok\s+\.pill\.conn-dot-mobile[\s\S]*?display:\s*inline-flex;[\s\S]*?width:\s*30px;[\s\S]*?pointer-events:\s*none;/);
  });
});
