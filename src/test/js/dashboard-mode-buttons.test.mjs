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
      if (force) set.add(c); else set.delete(c);
      return Boolean(force);
    },
    contains(c) { return set.has(c); }
  };
}

function createFakeEl(tagName = "div") {
  const attrs = new Map();
  const listeners = new Map();
  const children = [];
  const subEls = new Map();
  let _className = "";
  let _innerHTML = "";
  const el = {
    tagName: tagName.toUpperCase(),
    dataset: {},
    style: {},
    value: "",
    textContent: "",
    classList: createClassList(),
    get className() { return _className; },
    set className(v) { _className = String(v); },
    get innerHTML() { return _innerHTML; },
    set innerHTML(html) {
      _innerHTML = String(html);
      // Provision the sub-elements queried by createRoomCard / updateRoomCard
      if (el.tagName === "ARTICLE") {
        subEls.set('[data-field="roomName"]', createFakeEl("h3"));
        subEls.set('[data-action="mode-toggle"]', createFakeEl("button"));
        subEls.set('[data-action="step-down"]', createFakeEl("button"));
        subEls.set('[data-action="step-up"]', createFakeEl("button"));
        subEls.set('[data-field="slider"]', createFakeEl("input"));
        subEls.set('[data-field="airTemp"]', createFakeEl("div"));
        subEls.set('[data-field="heating"]', createFakeEl("div"));
        subEls.set('[data-field="presence"]', createFakeEl("div"));
        subEls.set('[data-field="setpoint"]', createFakeEl("span"));
        subEls.set(".setpoint-num", createFakeEl("div"));
        subEls.set(".temps-row", createFakeEl("div"));
        subEls.set(".room-climate", createFakeEl("div"));
        const meter = createFakeEl("div");
        meter.children = Array.from({ length: 16 }, () => createFakeEl("span"));
        subEls.set('[data-field="segMeter"]', meter);
      }
    },
    setAttribute(k, v) { attrs.set(k, String(v)); },
    getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
    removeAttribute(k) { attrs.delete(k); },
    addEventListener(type, fn) {
      const list = listeners.get(type) || [];
      list.push(fn);
      listeners.set(type, list);
    },
    removeEventListener(type, fn) {
      const list = listeners.get(type) || [];
      listeners.set(type, list.filter((f) => f !== fn));
    },
    async click() {
      const list = listeners.get("click") || [];
      for (const fn of list) {
        await fn({ target: el });
      }
    },
    dispatch(type) {
      const list = listeners.get(type) || [];
      for (const fn of list) {
        fn({ target: el });
      }
    },
    appendChild(child) {
      children.push(child);
      return child;
    },
    remove() {},
    querySelector(selector) {
      if (subEls.has(selector)) return subEls.get(selector);
      const roomMatch = selector.match(/^\[data-room="(.+)"\]$/);
      if (roomMatch) {
        return children.find((c) => c.dataset.room === roomMatch[1]) || null;
      }
      return null;
    }
  };
  return el;
}

function createFakeFanMeter() {
  const el = createFakeEl("span");
  el.children = Array.from({ length: 3 }, () => createFakeEl("svg"));
  return el;
}

const byId = new Map([
  ["app-title", createFakeEl("h1")],
  ["home-alert-banners", createFakeEl("div")],
  ["banner-vallox-fault", createFakeEl("div")],
  ["banner-vallox-fault-desc", createFakeEl("div")],
  ["btn-banner-vallox-info", createFakeEl("button")],
  ["banner-vallox-filter", createFakeEl("div")],
  ["banner-vallox-filter-desc", createFakeEl("div")],
  ["banner-vallox-adjust", createFakeEl("div")],
  ["banner-vallox-adjust-desc", createFakeEl("div")],
  ["banner-vallox-adjust-desc-mobile", createFakeEl("div")],
  ["tab-dashboard", createFakeEl("section")],
  ["tab-baos", createFakeEl("section")],
  ["vent-card", createFakeEl("div")],
  ["vent-card-title", createFakeEl("div")],
  ["vent-stat-fan", createFakeFanMeter()],
  ["vent-stat-out", createFakeEl("span")],
  ["vent-stat-sup", createFakeEl("span")],
  ["vent-stat-co2", createFakeEl("span")],
  ["vent-heating-pill", createFakeEl("span")],
  ["vent-mode-segmented", createFakeEl("div")],
  ["btn-vent-home", createFakeEl("button")],
  ["btn-vent-away", createFakeEl("button")],
  ["btn-vent-boost", createFakeEl("button")],
  ["btn-vent-cooling", createFakeEl("button")],
  ["btn-vent-fireplace", createFakeEl("button")],
  ["rooms-grid", createFakeEl("div")],
  ["toast-container", createFakeEl("div")]
]);

const tabBtns = [
  Object.assign(createFakeEl("button"), { dataset: { tab: "dashboard" } }),
  Object.assign(createFakeEl("button"), { dataset: { tab: "baos" } })
];

globalThis.document = {
  title: "",
  getElementById(id) { return byId.get(id) || null; },
  createElement(tag) { return createFakeEl(tag); },
  querySelectorAll(selector) {
    if (selector === ".tab") return tabBtns;
    if (selector === ".tab-panel") return [byId.get("tab-dashboard"), byId.get("tab-baos")];
    return [];
  },
  querySelector(selector) {
    const roomMatch = selector.match(/^\.room-card\[data-room="(.+)"\]$/);
    if (roomMatch) {
      return byId.get("rooms-grid").querySelector(`[data-room="${roomMatch[1]}"]`);
    }
    const tabMatch = selector.match(/^\.tab\[data-tab="(.+)"\]$/);
    if (tabMatch) {
      return tabBtns.find((b) => b.dataset.tab === tabMatch[1]) || null;
    }
    return null;
  }
};
globalThis.window = {
  addEventListener() {},
  removeEventListener() {}
};

const realFetch = globalThis.fetch;
let fetchCalls = [];
globalThis.fetch = async (url, opts = {}) => {
  fetchCalls.push({ url, method: opts.method, body: opts.body ? JSON.parse(opts.body) : undefined });
  return {
    ok: true,
    status: 200,
    async json() { return { ok: true }; }
  };
};

let currentState = null;
const { calcEffectiveVentFanPct, calcVentFanLevel, formatValloxBanners, initVentilation, renderApartment } = await import("../../main/resources/static/js/dashboard/ventilation.js");
const { initRoomCards, renderRooms } = await import("../../main/resources/static/js/dashboard/room-cards.js");
const { calcSegmentFillCount, renderLcdHeatingHtml, renderLcdPresenceHtml, renderLcdTempHtml, renderSetpointIconSvg } = await import("../../main/resources/static/js/dashboard/room-svg.js");
const { initMechTitles, renderMechTitleHtml } = await import("../../main/resources/static/js/core/mech-font.js");
initVentilation(() => currentState);
initRoomCards(() => currentState);

describe("Home view Home and Away buttons", () => {
  beforeEach(() => {
    fetchCalls = [];
    currentState = {
      apartment: {
        ventilationHome: true,
        cooling: { state: "ENABLED", buttonLabel: "Cooling 25min" },
        boost: { state: "ENABLED", buttonLabel: "Boost 25min" },
        fireplace: { state: "ENABLED", buttonLabel: "Fireplace" }
      },
      rooms: [
        { id: "elutuba", name: "Elutuba", home: true, heating: false, airTemp: 22.0, setpoint: 22.0 }
      ]
    };
    renderApartment(currentState.apartment);
    renderRooms(currentState.rooms);
  });

  after(() => {
    globalThis.fetch = realFetch;
  });

  it("ignores clicks on Ventilation Home when Home is already active, but allows Away", async () => {
    const homeBtn = byId.get("btn-vent-home");
    const awayBtn = byId.get("btn-vent-away");

    assert.equal(homeBtn.className, "seg-btn active-home");
    assert.equal(homeBtn.getAttribute("aria-disabled"), "true");
    assert.equal(homeBtn.getAttribute("aria-pressed"), "true");
    assert.equal(awayBtn.className, "seg-btn");
    assert.equal(awayBtn.getAttribute("aria-disabled"), "false");
    assert.equal(awayBtn.getAttribute("aria-pressed"), "false");

    await homeBtn.click();
    assert.equal(fetchCalls.length, 0);

    await awayBtn.click();
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/apartment/ventilation",
      method: "POST",
      body: { home: false }
    });
  });

  it("ignores clicks on Ventilation Away when Away is already active, but allows Home", async () => {
    currentState.apartment.ventilationHome = false;
    renderApartment(currentState.apartment);

    const homeBtn = byId.get("btn-vent-home");
    const awayBtn = byId.get("btn-vent-away");

    assert.equal(homeBtn.className, "seg-btn");
    assert.equal(homeBtn.getAttribute("aria-disabled"), "false");
    assert.equal(homeBtn.getAttribute("aria-pressed"), "false");
    assert.equal(awayBtn.className, "seg-btn active-away");
    assert.equal(awayBtn.getAttribute("aria-disabled"), "true");
    assert.equal(awayBtn.getAttribute("aria-pressed"), "true");

    await awayBtn.click();
    assert.equal(fetchCalls.length, 0);

    await homeBtn.click();
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/apartment/ventilation",
      method: "POST",
      body: { home: true }
    });
  });

  it("keeps Ventilation Home pressable while an override mode (Boost/Cooling/Fireplace) is running", async () => {
    for (const override of ["cooling", "boost", "fireplace"]) {
      fetchCalls = [];
      currentState.apartment = {
        ventilationHome: true,
        cooling: { state: override === "cooling" ? "RUNNING" : "ENABLED", buttonLabel: "Cooling 25min" },
        boost: { state: override === "boost" ? "RUNNING" : "ENABLED", buttonLabel: "Boost 25min" },
        fireplace: { state: override === "fireplace" ? "RUNNING" : "ENABLED", buttonLabel: "Fireplace" }
      };
      renderApartment(currentState.apartment);

      const homeBtn = byId.get("btn-vent-home");
      assert.equal(homeBtn.className, "seg-btn");
      assert.equal(homeBtn.getAttribute("aria-disabled"), "false");
      assert.equal(homeBtn.getAttribute("aria-pressed"), "false");

      await homeBtn.click();
      assert.equal(fetchCalls.length, 1, `Home should stop ${override} override`);
      assert.deepEqual(fetchCalls[0].body, { home: true });
    }
  });

  it("toggles room Home and Away via the round mode button and updates the LCD presence indicator", async () => {
    const card = byId.get("rooms-grid").querySelector('[data-room="elutuba"]');
    const toggleBtn = card.querySelector('[data-action="mode-toggle"]');
    const presence = card.querySelector('[data-field="presence"]');

    assert.equal(toggleBtn.getAttribute("aria-checked"), "true");
    assert.equal(toggleBtn.getAttribute("data-state"), "home");
    assert.equal(presence.getAttribute("data-state"), "home");
    assert.equal(presence.getAttribute("aria-label"), "Mode: Home");
    assert.ok(presence.innerHTML.includes('class="lcd-presence-home lcd-presence-lit"'));
    assert.ok(presence.innerHTML.includes('class="lcd-presence-away lcd-presence-ghost"'));

    await toggleBtn.click();
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/rooms/elutuba/mode",
      method: "POST",
      body: { home: false }
    });

    fetchCalls = [];
    currentState.rooms[0].home = false;
    renderRooms(currentState.rooms);

    assert.equal(toggleBtn.getAttribute("aria-checked"), "false");
    assert.equal(toggleBtn.getAttribute("data-state"), "away");
    assert.equal(presence.getAttribute("data-state"), "away");
    assert.equal(presence.getAttribute("aria-label"), "Mode: Away");
    assert.ok(presence.innerHTML.includes('class="lcd-presence-home lcd-presence-ghost"'));
    assert.ok(presence.innerHTML.includes('class="lcd-presence-away lcd-presence-lit"'));

    await toggleBtn.click();
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0], {
      url: "/api/rooms/elutuba/mode",
      method: "POST",
      body: { home: true }
    });
  });

  it("handles unknown Home/Away state cleanly for Ventilation buttons and room mode button", async () => {
    currentState.apartment.ventilationHome = null;
    currentState.rooms[0].home = null;
    renderApartment(currentState.apartment);
    renderRooms(currentState.rooms);

    await byId.get("btn-vent-home").click();
    await byId.get("btn-vent-away").click();

    const card = byId.get("rooms-grid").querySelector('[data-room="elutuba"]');
    const toggleBtn = card.querySelector('[data-action="mode-toggle"]');
    const presence = card.querySelector('[data-field="presence"]');
    assert.equal(toggleBtn.getAttribute("data-state"), "unknown");
    assert.equal(toggleBtn.getAttribute("aria-checked"), "false");
    assert.equal(presence.getAttribute("data-state"), "unknown");
    assert.equal(presence.getAttribute("aria-label"), "Mode: unavailable");
    assert.ok(presence.innerHTML.includes('class="lcd-presence-home lcd-presence-ghost"'));
    assert.ok(presence.innerHTML.includes('class="lcd-presence-away lcd-presence-ghost"'));

    await toggleBtn.click();
    assert.equal(fetchCalls.length, 3);
    assert.deepEqual(fetchCalls[2], {
      url: "/api/rooms/elutuba/mode",
      method: "POST",
      body: { home: true }
    });
  });

  it("highlights CO2 telemetry reading in yellow only when Auto CO2 is enabled", () => {
    const co2El = byId.get("vent-stat-co2");
    const segmented = byId.get("vent-mode-segmented");

    // Disabled by default -> grey CO2 telemetry, no tooltip or modes outline
    assert.equal(co2El.classList.contains("is-auto"), false);
    assert.equal(co2El.getAttribute("data-tooltip"), null);
    assert.equal(segmented.classList.contains("auto-controlled"), false);
    assert.equal(segmented.classList.contains("auto-paused"), false);

    // Enabled and active -> yellow CO2 telemetry with thresholds tooltip
    currentState.apartment.co2Auto = {
      enabled: true,
      paused: false,
      pauseReason: null,
      pillLabel: "Auto"
    };
    renderApartment(currentState.apartment, { connected: true }, "live", { co2Ppm: 618 });
    assert.equal(co2El.textContent, "CO2:618PPM");
    assert.equal(co2El.classList.contains("is-auto"), true);
    assert.equal(segmented.classList.contains("auto-controlled"), false);
    assert.equal(segmented.classList.contains("auto-paused"), false);
    const activeTip = co2El.getAttribute("data-tooltip");
    assert.ok(activeTip.includes("450 ppm"));
    assert.ok(activeTip.includes("480 ppm"));
    assert.ok(activeTip.includes("800 ppm"));

    // Paused by manual override -> still enabled (yellow) with pause reason tooltip
    currentState.apartment.co2Auto = {
      enabled: true,
      paused: true,
      pauseReason: "manual",
      manualPauseRemainingMinutes: 24,
      pillLabel: "Auto (Paused)"
    };
    renderApartment(currentState.apartment);
    assert.equal(co2El.classList.contains("is-auto"), true);
    assert.equal(segmented.classList.contains("auto-controlled"), false);
    assert.equal(segmented.classList.contains("auto-paused"), false);
    assert.ok(co2El.getAttribute("data-tooltip").includes("24 min"));

    // Paused by Fireplace
    currentState.apartment.co2Auto = {
      enabled: true,
      paused: true,
      pauseReason: "fireplace",
      pillLabel: "Auto (Paused)"
    };
    renderApartment(currentState.apartment);
    assert.equal(co2El.classList.contains("is-auto"), true);
    assert.ok(co2El.getAttribute("data-tooltip").includes("Fireplace"));

    // Paused by Cooling
    currentState.apartment.co2Auto = {
      enabled: true,
      paused: true,
      pauseReason: "cooling",
      pillLabel: "Auto (Paused)"
    };
    renderApartment(currentState.apartment);
    assert.equal(co2El.classList.contains("is-auto"), true);
    assert.ok(co2El.getAttribute("data-tooltip").includes("Cooling"));

    // Paused by Vallox offline
    currentState.apartment.co2Auto = {
      enabled: true,
      paused: true,
      pauseReason: "offline",
      pillLabel: "Auto (Paused)"
    };
    renderApartment(currentState.apartment);
    assert.equal(co2El.classList.contains("is-auto"), true);
    assert.equal(segmented.classList.contains("auto-controlled"), false);
    assert.equal(segmented.classList.contains("auto-paused"), false);
    assert.ok(co2El.getAttribute("data-tooltip").includes("Vallox is offline"));

    // Disabled again -> grey CO2 telemetry even with live ppm, tooltip cleared
    currentState.apartment.co2Auto = { enabled: false, paused: false };
    renderApartment(currentState.apartment, { connected: true }, "live", { co2Ppm: 618 });
    assert.equal(co2El.textContent, "CO2:618PPM");
    assert.equal(co2El.classList.contains("is-auto"), false);
    assert.equal(co2El.getAttribute("data-tooltip"), null);
    assert.equal(segmented.classList.contains("auto-controlled"), false);
    assert.equal(segmented.classList.contains("auto-paused"), false);
  });

  it("disables all five Ventilation mode buttons (including active Away/Home) when Vallox is offline", async () => {
    currentState.apartment = {
      valloxConnected: false,
      ventilationHome: false,
      cooling: { state: "DISABLED", buttonLabel: "Cooling 25min", disabledReasons: ["Vallox ventilation data is missing"] },
      boost: { state: "DISABLED", buttonLabel: "Boost 25min", disabledReason: "Vallox ventilation data is missing" },
      fireplace: { state: "DISABLED", buttonLabel: "Fireplace", disabledReason: "Vallox ventilation data is missing" }
    };
    currentState.connections = { vallox: { connected: false } };
    renderApartment(currentState.apartment, currentState.connections.vallox);

    for (const id of ["btn-vent-home", "btn-vent-away", "btn-vent-boost", "btn-vent-cooling", "btn-vent-fireplace"]) {
      const btn = byId.get(id);
      assert.equal(btn.className, "seg-btn seg-btn-disabled", `${id} should be disabled when Vallox is offline`);
      assert.equal(btn.getAttribute("aria-disabled"), "true");
      assert.equal(btn.getAttribute("aria-pressed"), "false");
      assert.ok(btn.getAttribute("data-tooltip"), `${id} should have a disabled tooltip`);
    }

    await byId.get("btn-vent-home").click();
    await byId.get("btn-vent-away").click();
    assert.equal(fetchCalls.length, 0, "Clicking disabled Home/Away while Vallox is offline must not call API");

    // Reconnect Vallox -> Away becomes active again and Home becomes clickable
    currentState.apartment.valloxConnected = true;
    currentState.connections.vallox.connected = true;
    renderApartment(currentState.apartment, currentState.connections.vallox);

    assert.equal(byId.get("btn-vent-away").className, "seg-btn active-away");
    assert.equal(byId.get("btn-vent-home").className, "seg-btn");
    assert.equal(byId.get("btn-vent-home").getAttribute("data-tooltip"), null);

    await byId.get("btn-vent-home").click();
    assert.equal(fetchCalls.length, 1);
    assert.deepEqual(fetchCalls[0].body, { home: true });
  });

  it("shows Filter Reminder banner when due or in demo mode, and generic Fault banner when Vallox has an active fault", async () => {
    const container = byId.get("home-alert-banners");
    const faultBanner = byId.get("banner-vallox-fault");
    const faultDesc = byId.get("banner-vallox-fault-desc");
    const filterBanner = byId.get("banner-vallox-filter");
    const filterDesc = byId.get("banner-vallox-filter-desc");

    // 1. Live mode, healthy Vallox, filter not due -> both banners hidden
    renderApartment(
      currentState.apartment,
      { connected: true, filterChangeDue: false, filterNextChangeDate: "2027-02-07", hasActiveFault: false },
      "live"
    );
    assert.equal(container.classList.contains("hidden"), true);
    assert.equal(faultBanner.classList.contains("hidden"), true);
    assert.equal(filterBanner.classList.contains("hidden"), true);

    // 2. Demo mode -> Filter Reminder banner is ALWAYS shown even if filterChangeDue is false
    renderApartment(
      currentState.apartment,
      { connected: true, filterChangeDue: false, filterNextChangeDate: "2026-11-27", hasActiveFault: false },
      "demo"
    );
    assert.equal(container.classList.contains("hidden"), false);
    assert.equal(filterBanner.classList.contains("hidden"), false);
    assert.equal(faultBanner.classList.contains("hidden"), true);
    assert.match(filterDesc.textContent, /2026-11-27/);

    // 3. Live mode, filter due AND active fault -> both banners shown; fault banner stays generic
    renderApartment(
      currentState.apartment,
      {
        connected: true,
        filterChangeDue: true,
        filterNextChangeDate: "2026-11-01",
        hasActiveFault: true,
        faults: [{ code: 1, message: "Extract air fan", active: true }]
      },
      "live"
    );
    assert.equal(container.classList.contains("hidden"), false);
    assert.equal(filterBanner.classList.contains("hidden"), false);
    assert.equal(faultBanner.classList.contains("hidden"), false);
    assert.match(faultDesc.textContent, /Info tab/);
    assert.doesNotMatch(faultDesc.textContent, /Extract air fan/);

    // Clicking View Info navigates to the Info (baos) tab
    await byId.get("btn-banner-vallox-info").click();
    assert.equal(byId.get("tab-baos").classList.contains("active"), true);
    assert.equal(tabBtns[1].classList.contains("active"), true);

    // 4. Live mode while Vallox is offline -> banners hidden
    const offlineBanner = formatValloxBanners(
      { connected: false, filterChangeDue: true, hasActiveFault: true, supplyHeatingAdjustMode: 1 },
      "live",
      false
    );
    assert.equal(offlineBanner.showFilter, false);
    assert.equal(offlineBanner.showFault, false);
    assert.equal(offlineBanner.showAdjust, false);
    assert.equal(offlineBanner.showContainer, false);
  });

  it("shows Heating Adjustment warning banner only when Vallox is online and mode is not Supply air", () => {
    const container = byId.get("home-alert-banners");
    const adjustBanner = byId.get("banner-vallox-adjust");
    const adjustDesc = byId.get("banner-vallox-adjust-desc");
    const adjustMobileDesc = byId.get("banner-vallox-adjust-desc-mobile");

    // 1. Supply air (0) -> hidden
    renderApartment(
      currentState.apartment,
      {
        connected: true,
        filterChangeDue: false,
        hasActiveFault: false,
        supplyHeatingAdjustMode: 0,
        supplyHeatingAdjustModeLabel: "Supply air"
      },
      "live"
    );
    assert.equal(container.classList.contains("hidden"), true);
    assert.equal(adjustBanner.classList.contains("hidden"), true);

    // 2. Extract air (1) -> visible with Extract air text
    renderApartment(
      currentState.apartment,
      {
        connected: true,
        filterChangeDue: false,
        hasActiveFault: false,
        supplyHeatingAdjustMode: 1,
        supplyHeatingAdjustModeLabel: "Extract air"
      },
      "live"
    );
    assert.equal(container.classList.contains("hidden"), false);
    assert.equal(adjustBanner.classList.contains("hidden"), false);
    assert.match(adjustDesc.textContent, /Extract air/);
    assert.match(adjustMobileDesc.textContent, /Extract air/);

    // 3. Cooling (2) without explicit label -> falls back to Cooling
    renderApartment(
      currentState.apartment,
      {
        connected: true,
        filterChangeDue: false,
        hasActiveFault: false,
        supplyHeatingAdjustMode: 2
      },
      "live"
    );
    assert.equal(container.classList.contains("hidden"), false);
    assert.equal(adjustBanner.classList.contains("hidden"), false);
    assert.match(adjustDesc.textContent, /Cooling/);
    assert.match(adjustMobileDesc.textContent, /Cooling/);
  });

  it("renders VALLOX_096_MV live telemetry (3-slot fan meter, OUT, SUP, CO2) and BMS post-heater state labels", () => {
    assert.equal(calcVentFanLevel(0, true), 1);
    assert.equal(calcVentFanLevel(39.9, true), 1);
    assert.equal(calcVentFanLevel(40, true), 2);
    assert.equal(calcVentFanLevel(55, true), 2);
    assert.equal(calcVentFanLevel(55.1, true), 3);
    assert.equal(calcVentFanLevel(80, true), 3);
    assert.equal(calcVentFanLevel(45, false), 0);
    assert.equal(calcVentFanLevel(null, true), 0);

    const fanEl = byId.get("vent-stat-fan");
    const outEl = byId.get("vent-stat-out");
    const supEl = byId.get("vent-stat-sup");
    const co2El = byId.get("vent-stat-co2");
    const heatPill = byId.get("vent-heating-pill");
    const activeFanFlags = () => fanEl.children.map((icon) => icon.classList.contains("is-active"));

    currentState.apartment.ventilationHeating = true;
    renderApartment(
      currentState.apartment,
      { connected: true, fanSpeedPct: 35, outdoorAirTempC: 11.54, supplyAirTempC: 19.44 },
      "live",
      { co2Ppm: 618.4 }
    );
    assert.equal(fanEl.getAttribute("data-level"), "1");
    assert.deepEqual(activeFanFlags(), [true, false, false]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 35%");
    assert.equal(fanEl.getAttribute("aria-label"), "Fan: 35%");
    assert.equal(outEl.textContent, "OUT:11.5°C");
    assert.equal(supEl.textContent, "SUP:19.4°C");
    assert.equal(co2El.textContent, "CO2:618PPM");
    assert.equal(co2El.classList.contains("is-auto"), false);
    assert.equal(heatPill.textContent, "HEATER: ON");
    assert.equal(heatPill.className, "pill pill-heat");
    assert.equal(byId.get("vent-card").classList.contains("heating-on"), false);

    renderApartment(
      currentState.apartment,
      { connected: true, fanSpeedPct: 55, outdoorAirTempC: 11.54, supplyAirTempC: 19.44 },
      "live",
      { co2Ppm: 618.4 }
    );
    assert.equal(fanEl.getAttribute("data-level"), "2");
    assert.deepEqual(activeFanFlags(), [true, true, false]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 55%");

    renderApartment(
      currentState.apartment,
      { connected: true, fanSpeedPct: 72, outdoorAirTempC: 11.54, supplyAirTempC: 19.44 },
      "live",
      { co2Ppm: 618.4 }
    );
    assert.equal(fanEl.getAttribute("data-level"), "3");
    assert.deepEqual(activeFanFlags(), [true, true, true]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 72%");

    currentState.apartment.ventilationHeating = false;
    renderApartment(
      currentState.apartment,
      { connected: false, fanSpeedPct: 45, outdoorAirTempC: 11.54, supplyAirTempC: 19.44 },
      "live",
      { co2Ppm: null }
    );
    assert.equal(fanEl.getAttribute("data-level"), "0");
    assert.deepEqual(activeFanFlags(), [false, false, false]);
    assert.equal(fanEl.getAttribute("data-tooltip"), null);
    assert.equal(fanEl.getAttribute("aria-label"), "Fan: —");
    assert.equal(outEl.textContent, "OUT:—");
    assert.equal(supEl.textContent, "SUP:—");
    assert.equal(co2El.textContent, "CO2:—");
    assert.equal(co2El.classList.contains("is-auto"), false);
    assert.equal(heatPill.textContent, "IDLE");
    assert.equal(heatPill.className, "pill pill-idle hidden");

    currentState.apartment.ventilationHeating = null;
    renderApartment(currentState.apartment, { connected: true }, "live", { co2Ppm: null });
    assert.equal(fanEl.getAttribute("data-level"), "0");
    assert.deepEqual(activeFanFlags(), [false, false, false]);
    assert.equal(heatPill.textContent, "HEATER: —");
    assert.equal(heatPill.className, "pill pill-muted");
  });

  it("computes Home view vent fan level from the active Vallox mode speed (including Boost and Fireplace stovetop calc)", () => {
    const fanEl = byId.get("vent-stat-fan");
    const activeFanFlags = () => fanEl.children.map((icon) => icon.classList.contains("is-active"));

    const baseVallox = {
      connected: true,
      state: 0,
      extraTimerMinutes: 0,
      boostTimerMinutes: 0,
      boostActive: false,
      fireplaceTimerMinutes: 0,
      fireplaceActive: false,
      fanSpeedPct: 48,
      homeSpeedPct: 48,
      awaySpeedPct: 15,
      boostSpeedPct: 60,
      extraExtractFanPct: 54,
      extraSupplyFanPct: 46,
      fireplaceExtractFanPct: 0,
      fireplaceSupplyFanPct: 60
    };

    // Home mode (48%) -> 2 fans even if live fanSpeedPct lags at Away's 15%
    assert.equal(calcEffectiveVentFanPct({ ...baseVallox, fanSpeedPct: 15 }, currentState.apartment), 48);
    renderApartment(currentState.apartment, { ...baseVallox, fanSpeedPct: 15 }, "live");
    assert.equal(fanEl.getAttribute("data-level"), "2");
    assert.deepEqual(activeFanFlags(), [true, true, false]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 48%");

    // Away mode (15%) -> 1 fan even if live fanSpeedPct lags at Home's 48%
    assert.equal(calcEffectiveVentFanPct({ ...baseVallox, state: 1, fanSpeedPct: 48 }, currentState.apartment), 15);
    renderApartment(currentState.apartment, { ...baseVallox, state: 1, fanSpeedPct: 48 }, "live");
    assert.equal(fanEl.getAttribute("data-level"), "1");
    assert.deepEqual(activeFanFlags(), [true, false, false]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 15%");

    // Boost mode (60%) -> 3 fans even if live fanSpeedPct lags at Home's 48%
    const boostVallox = { ...baseVallox, boostTimerMinutes: 25, boostActive: true, boostSpeedPct: 60, fanSpeedPct: 48 };
    assert.equal(calcEffectiveVentFanPct(boostVallox, currentState.apartment), 60);
    renderApartment(currentState.apartment, boostVallox, "live");
    assert.equal(fanEl.getAttribute("data-level"), "3");
    assert.deepEqual(activeFanFlags(), [true, true, true]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 60%");

    // Cooling (EXTRA) mode: average of supply & extract
    const coolVallox = { ...baseVallox, extraTimerMinutes: 25, extraSupplyFanPct: 62, extraExtractFanPct: 58, fanSpeedPct: 48 };
    assert.equal(calcEffectiveVentFanPct(coolVallox, currentState.apartment), 60);
    renderApartment(currentState.apartment, coolVallox, "live");
    assert.equal(fanEl.getAttribute("data-level"), "3");
    assert.deepEqual(activeFanFlags(), [true, true, true]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 60%");

    // Fireplace mode: (supply - extract) * 1.3 clamped 0..100 (stovetop fan adjustment)
    // (60 - 0) * 1.3 = 78% -> 3 fans
    const fpHigh = { ...baseVallox, fireplaceTimerMinutes: 15, fireplaceActive: true, fireplaceSupplyFanPct: 60, fireplaceExtractFanPct: 0, fanSpeedPct: 30 };
    assert.equal(calcEffectiveVentFanPct(fpHigh, currentState.apartment), 78);
    renderApartment(currentState.apartment, fpHigh, "live");
    assert.equal(fanEl.getAttribute("data-level"), "3");
    assert.deepEqual(activeFanFlags(), [true, true, true]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 78%");

    // (70 - 40) * 1.3 = 39% -> 1 fan (even if fanSpeedPct is 55%)
    const fpLow = { ...baseVallox, fireplaceTimerMinutes: 15, fireplaceActive: true, fireplaceSupplyFanPct: 70, fireplaceExtractFanPct: 40, fanSpeedPct: 55 };
    assert.equal(calcEffectiveVentFanPct(fpLow, currentState.apartment), 39);
    renderApartment(currentState.apartment, fpLow, "live");
    assert.equal(fanEl.getAttribute("data-level"), "1");
    assert.deepEqual(activeFanFlags(), [true, false, false]);
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 39%");

    // Overflow capped at 100%: (90 - 0) * 1.3 = 117 -> 100% -> 3 fans
    const fpCap = { ...baseVallox, fireplaceTimerMinutes: 15, fireplaceActive: true, fireplaceSupplyFanPct: 90, fireplaceExtractFanPct: 0 };
    assert.equal(calcEffectiveVentFanPct(fpCap, currentState.apartment), 100);
    renderApartment(currentState.apartment, fpCap, "live");
    assert.equal(fanEl.getAttribute("data-level"), "3");
    assert.equal(fanEl.getAttribute("data-tooltip"), "Fan: 100%");

    // Negative difference clamped at 0%: (20 - 50) * 1.3 = -39 -> 0% -> 1 fan
    assert.equal(
      calcEffectiveVentFanPct({ ...baseVallox, fireplaceTimerMinutes: 15, fireplaceActive: true, fireplaceSupplyFanPct: 20, fireplaceExtractFanPct: 50 }),
      0
    );

    // Mode precedence: Cooling > Boost > Fireplace
    assert.equal(
      calcEffectiveVentFanPct({ ...baseVallox, extraTimerMinutes: 10, boostTimerMinutes: 20, fireplaceTimerMinutes: 15 }),
      50
    );
    assert.equal(
      calcEffectiveVentFanPct({ ...baseVallox, boostTimerMinutes: 20, fireplaceTimerMinutes: 15 }),
      60
    );
  });

  it("renders room card LCD temperature and 16-segment temperature bar without valve pills or bus addresses", () => {
    assert.equal(calcSegmentFillCount(18.0), 0);
    assert.equal(calcSegmentFillCount(22.0), 8);
    assert.equal(calcSegmentFillCount(23.5), 11);
    assert.equal(calcSegmentFillCount(26.0), 16);

    const rooms = [
      {
        id: "vannituba",
        name: "Vannituba",
        hasFloorSensor: true,
        home: true,
        heating: true,
        airTemp: 23.1,
        floorTemp: 25.4,
        setpoint: 23.5,
        gas: { airTemp: "5/1/9", floorTemp: "5/1/6" }
      }
    ];
    currentState.rooms = rooms;
    renderRooms(rooms);

    const card = byId.get("rooms-grid").querySelector('[data-room="vannituba"]');
    assert.equal(card.innerHTML.includes("5/1/9"), false);
    assert.equal(card.innerHTML.includes("AIR_T"), false);
    assert.equal(card.innerHTML.includes("FLR_T"), false);
    assert.equal(card.innerHTML.includes("−0.5"), false);
    assert.equal(card.innerHTML.includes("+0.5"), false);
    assert.ok(card.innerHTML.includes('class="room-jog-well"'));
    assert.ok(card.innerHTML.includes('class="room-mode-btn"'));
    assert.equal(card.innerHTML.includes('class="room-mode-breaker"'), false);
    assert.equal(card.innerHTML.includes(">HOME<"), false);
    assert.equal(card.innerHTML.includes(">AWAY<"), false);
    // Triangular 3D extruded jog keys and matching textless round mode key render inline SVGs
    assert.ok(card.innerHTML.includes('class="jog-tri-svg"'));
    assert.ok(card.innerHTML.includes('class="jog-tri-skirt"'));
    assert.ok(card.innerHTML.includes('class="jog-tri-face"'));
    assert.ok(card.innerHTML.includes('class="room-mode-svg"'));
    assert.ok(card.innerHTML.includes('class="room-mode-skirt"'));
    assert.ok(card.innerHTML.includes('class="room-mode-face"'));
    assert.equal(card.innerHTML.includes(">−<"), false);
    assert.equal(card.innerHTML.includes(">+<"), false);
    assert.equal(card.innerHTML.includes(">SETPOINT<"), false);
    assert.ok(card.innerHTML.includes('class="setpoint-icon"'));
    assert.ok(card.innerHTML.includes('aria-label="Setpoint"'));
    assert.ok(card.innerHTML.includes('data-tooltip="Setpoint"'));
    const setpointIconSvg = renderSetpointIconSvg();
    assert.ok(setpointIconSvg.includes('class="setpoint-icon-svg"'));
    assert.ok(setpointIconSvg.includes('class="setpoint-icon-stem"'));
    assert.ok(setpointIconSvg.includes('class="setpoint-icon-mercury"'));
    assert.ok(setpointIconSvg.includes('class="setpoint-icon-bulb"'));
    assert.ok(setpointIconSvg.includes('class="setpoint-icon-pointer"'));
    // Secondary temperature readout is hidden on Vannituba so the LCD right area hosts the presence indicator
    assert.equal(card.innerHTML.includes('data-field="floorTemp"'), false);
    assert.equal(card.innerHTML.includes('class="floor-box"'), false);
    assert.equal(card.innerHTML.includes('class="lcd-micro-icon"'), false);
    assert.ok(card.innerHTML.includes('class="lcd-indicators"'));
    assert.ok(card.innerHTML.includes('data-field="heating"'));
    assert.ok(card.innerHTML.includes('data-field="presence"'));
    assert.ok(
      card.innerHTML.indexOf('data-field="heating"') < card.innerHTML.indexOf('data-field="presence"'),
      "LCD heating indicator must appear left of the Home/Away presence indicator"
    );
    // Classic KNX heat waves LCD indicator (mono lit when on, ghost when off/unknown)
    const heatOnSvg = renderLcdHeatingHtml(true);
    const heatOffSvg = renderLcdHeatingHtml(false);
    const heatUnknownSvg = renderLcdHeatingHtml(null);
    assert.ok(heatOnSvg.includes('class="lcd-heating-svg"'));
    assert.ok(heatOnSvg.includes('class="lcd-heating-lit"'));
    assert.ok(heatOnSvg.includes('class="lcd-heating-waves"'));
    assert.ok(heatOnSvg.includes('class="lcd-heating-base"'));
    assert.ok(heatOffSvg.includes('class="lcd-heating-ghost"'));
    assert.ok(heatUnknownSvg.includes('class="lcd-heating-ghost"'));
    // Dual-mask ghost LCD keeps the open-bottom square constant and offsets the Away figure to the right
    const homePresenceSvg = renderLcdPresenceHtml(true);
    const awayPresenceSvg = renderLcdPresenceHtml(false);
    assert.ok(homePresenceSvg.includes('d="M7.5,25.5 H1.5 V1.5 H25.5 V25.5 H19.5"'));
    assert.ok(awayPresenceSvg.includes('d="M7.5,25.5 H1.5 V1.5 H25.5 V25.5 H19.5"'));
    assert.ok(awayPresenceSvg.includes('transform="translate(27,-2.6)"'));

    // Crazy 5 vector font rendered on both Vallox card (without underscores) and room cards
    const ventTitle = byId.get("vent-card-title");
    assert.equal(ventTitle.getAttribute("aria-label"), "VENTILATSIOON");
    assert.equal(ventTitle.getAttribute("data-mech-text"), "VENTILATSIOON");
    assert.equal(ventTitle.innerHTML.includes("_"), false);
    assert.ok(ventTitle.innerHTML.includes("mech-glyph"));
    assert.ok(ventTitle.innerHTML.includes("mech-word"));
    assert.ok(ventTitle.innerHTML.includes("mech-cut"));

    const roomTitle = card.querySelector('[data-field="roomName"]');
    assert.equal(roomTitle.getAttribute("aria-label"), "Vannituba");
    assert.equal(roomTitle.getAttribute("data-mech-text"), "Vannituba");
    assert.ok(roomTitle.innerHTML.includes("mech-glyph"));
    for (const title of [
      "VENTILATSIOON",
      "Magamistuba",
      "Elutuba",
      "Scheduled Timers",
      "Live KNX Bus Telegrams",
      "Live Vallox WebSocket Events",
      "Live CO₂ Sensor Readings",
      "Application Server Logs",
      "Vallox 096 MV L",
      "Shelly Smart Plug",
      "SCD30 CO₂ Sensor",
      "BAOS 777 REST Gateway",
      "KNXnet/IP Tunnelling",
      "Java 21 Server",
      "Estimated Monthly Heating Cost"
    ]) {
      assert.equal(renderMechTitleHtml(title).includes("mech-fallback"), false, `Unexpected fallback glyph in "${title}"`);
    }

    const fakeTitleEl = createFakeEl("div");
    fakeTitleEl.textContent = "SCD30 CO₂ Sensor";
    initMechTitles({ querySelectorAll: () => [fakeTitleEl] });
    assert.equal(fakeTitleEl.getAttribute("aria-label"), "SCD30 CO₂ Sensor");
    assert.equal(fakeTitleEl.getAttribute("data-mech-text"), "SCD30 CO₂ Sensor");
    assert.ok(fakeTitleEl.innerHTML.includes("mech-word"));
    assert.equal(fakeTitleEl.innerHTML.includes("mech-fallback"), false);

    const primaryLcd = card.querySelector('[data-field="airTemp"]');
    // Vannituba displays only the higher sensor on the single LCD readout (floor 25.4 > air 23.1)
    assert.equal(primaryLcd.getAttribute("data-lcd-val"), "25.4");
    assert.equal(primaryLcd.getAttribute("aria-label"), "Floor temperature: 25.4 °C");
    assert.ok(primaryLcd.innerHTML.includes("seg-digit"));
    assert.ok(primaryLcd.innerHTML.includes("seg-unit"));
    assert.ok(renderLcdTempHtml(null).includes("seg-ghost"));
    assert.equal(card.innerHTML.includes('data-field="heatingPill"'), false);
    assert.equal(card.innerHTML.includes("VALVE:"), false);
    assert.equal(card.querySelector('[data-field="heatingPill"]'), null);

    // When air temp > floor temp, single LCD shows air temp
    renderRooms([{ ...rooms[0], airTemp: 25.6, floorTemp: 25.0 }]);
    assert.equal(primaryLcd.getAttribute("data-lcd-val"), "25.6");
    assert.equal(primaryLcd.getAttribute("aria-label"), "Air temperature: 25.6 °C");

    // Equal displayed temperatures -> prefers air temp label
    renderRooms([{ ...rooms[0], airTemp: 24.02, floorTemp: 24.04 }]);
    assert.equal(primaryLcd.getAttribute("data-lcd-val"), "24.0");
    assert.equal(primaryLcd.getAttribute("aria-label"), "Air temperature: 24.0 °C");

    // Missing one sensor -> shows the available sensor
    renderRooms([{ ...rooms[0], airTemp: null, floorTemp: 25.0 }]);
    assert.equal(primaryLcd.getAttribute("data-lcd-val"), "25.0");
    assert.equal(primaryLcd.getAttribute("aria-label"), "Floor temperature: 25.0 °C");

    renderRooms([{ ...rooms[0], airTemp: 23.0, floorTemp: null }]);
    assert.equal(primaryLcd.getAttribute("data-lcd-val"), "23.0");
    assert.equal(primaryLcd.getAttribute("aria-label"), "Air temperature: 23.0 °C");

    renderRooms([{ ...rooms[0], airTemp: null, floorTemp: null }]);
    assert.equal(primaryLcd.getAttribute("data-lcd-val"), "--.-");
    assert.equal(primaryLcd.getAttribute("aria-label"), "Air temperature: unavailable");

    const meter = card.querySelector('[data-field="segMeter"]');
    const lcdHeat = card.querySelector('[data-field="heating"]');
    // Heating state updates both the 16-segment bar highlight and the desktop LCD heat waves indicator
    renderRooms([{ ...rooms[0], heating: false }]);
    assert.equal(card.querySelector('[data-field="heatingPill"]'), null);
    assert.equal(meter.classList.contains("is-heat"), false);
    assert.equal(lcdHeat.getAttribute("data-state"), "off");
    assert.equal(lcdHeat.getAttribute("aria-label"), "Heating: off");
    assert.ok(lcdHeat.innerHTML.includes('class="lcd-heating-ghost"'));

    renderRooms([{ ...rooms[0], heating: null }]);
    assert.equal(card.querySelector('[data-field="heatingPill"]'), null);
    assert.equal(meter.classList.contains("is-heat"), false);
    assert.equal(lcdHeat.getAttribute("data-state"), "unknown");
    assert.equal(lcdHeat.getAttribute("aria-label"), "Heating: unavailable");
    assert.ok(lcdHeat.innerHTML.includes('class="lcd-heating-ghost"'));

    renderRooms(rooms);
    assert.equal(card.querySelector('[data-field="heatingPill"]'), null);
    assert.equal(meter.getAttribute("data-filled"), "11");
    assert.equal(meter.classList.contains("is-heat"), true);
    assert.equal(meter.children.filter((c) => c.classList.contains("is-lit")).length, 11);
    assert.equal(lcdHeat.getAttribute("data-state"), "on");
    assert.equal(lcdHeat.getAttribute("aria-label"), "Heating: on");
    assert.ok(lcdHeat.innerHTML.includes('class="lcd-heating-lit"'));

    // Stepping +0.5 immediately updates the 16-segment bar to 12 lit cells (24.0 °C)
    card.querySelector('[data-action="step-up"]').click();
    assert.equal(card.querySelector('[data-field="setpoint"]').textContent, "24.0");
    assert.equal(meter.getAttribute("data-filled"), "12");
    assert.equal(meter.children.filter((c) => c.classList.contains("is-lit")).length, 12);

    // Dragging the overlaid slider updates the 16-segment bar live (cancelling the stepper debounce cleanly)
    const slider = card.querySelector('[data-field="slider"]');
    slider.value = "20.0";
    slider.dispatch("pointerdown");
    slider.dispatch("input");
    assert.equal(card.querySelector('[data-field="setpoint"]').textContent, "20.0");
    assert.equal(meter.getAttribute("data-filled"), "4");
    assert.equal(meter.children.filter((c) => c.classList.contains("is-lit")).length, 4);
    slider.dispatch("blur");
  });
});
