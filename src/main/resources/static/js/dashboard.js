import { apiPost } from "./api.js";
import { $, activateTab, escapeHtml, fmtTemp, refreshActiveTooltip, setPill, TEMP_MAX, TEMP_MIN, toast } from "./ui.js";

const STEPPER_DEBOUNCE_MS = 700;
const COMMIT_GRACE_MS = 1200;
const SEG_METER_COUNT = 16;
const activeSliders = new Set();
const pendingSetpoints = new Map(); // roomId -> { value: number, timerId: number | null, reqId: number, committed?: boolean }
const roomModeInFlight = new Set();
let ventActionInFlight = false;
let nextSetpointReqId = 0;
let getStateRef = () => null;

function escapeSelectorVal(val) {
  if (typeof CSS !== "undefined" && typeof CSS.escape === "function") {
    return CSS.escape(String(val));
  }
  return String(val).replace(/["\\]/g, "\\$&");
}

function findRoomCard(roomId) {
  return document.querySelector(`.room-card[data-room="${escapeSelectorVal(roomId)}"]`);
}

function isValloxConnected(apt, vallox) {
  if (typeof vallox?.connected === "boolean") return vallox.connected;
  if (typeof apt?.valloxConnected === "boolean") return apt.valloxConnected;
  const connVallox = getStateRef()?.connections?.vallox;
  if (typeof connVallox?.connected === "boolean") return connVallox.connected;
  return true;
}

function isVentilationModeActive(apt, home, valloxOnline = true) {
  if (!apt || !valloxOnline) return false;
  const hasOverride = apt.cooling?.state === "RUNNING"
    || apt.boost?.state === "RUNNING"
    || apt.fireplace?.state === "RUNNING";
  return !hasOverride && apt.ventilationHome === home;
}

function renderModeBtn(btn, isActive, activeClass) {
  if (!btn) return;
  btn.className = isActive ? `seg-btn ${activeClass}` : "seg-btn";
  btn.setAttribute("aria-disabled", isActive ? "true" : "false");
  btn.setAttribute("aria-pressed", isActive ? "true" : "false");
  btn.removeAttribute("data-tooltip");
}

function renderVentModeBtn(btn, isActive, activeClass, valloxOnline, modeLabel) {
  if (!btn) return;
  if (!valloxOnline) {
    btn.className = "seg-btn seg-btn-disabled";
    btn.setAttribute("aria-disabled", "true");
    btn.setAttribute("aria-pressed", "false");
    btn.setAttribute("data-tooltip", `${modeLabel} disabled:\n• Vallox is offline`);
    return;
  }
  renderModeBtn(btn, isActive, activeClass);
}

async function setVentilationMode(home) {
  if (ventActionInFlight) return;
  const state = getStateRef();
  const apt = state?.apartment;
  const modeLabel = home ? "Home" : "Away";
  if (!isValloxConnected(apt, state?.connections?.vallox)) {
    toast(`${modeLabel} disabled: Vallox is offline`, "err");
    return;
  }
  if (isVentilationModeActive(apt, home, true)) return;
  ventActionInFlight = true;
  const wasCooling = apt?.cooling?.state === "RUNNING";
  const wasBoost = apt?.boost?.state === "RUNNING";
  const wasFireplace = apt?.fireplace?.state === "RUNNING";
  try {
    await apiPost("/api/apartment/ventilation", { home });
    if (wasCooling) toast(`Stopped Cooling & set Ventilation to ${modeLabel}`);
    else if (wasBoost) toast(`Stopped Boost & set Ventilation to ${modeLabel}`);
    else if (wasFireplace) toast(`Stopped Fireplace & set Ventilation to ${modeLabel}`);
    else toast(`Ventilation set to ${modeLabel} (5/0/3)`);
  } catch (e) {
    toast(e.message, "err");
  } finally {
    ventActionInFlight = false;
  }
}

function renderVentActionBtn(btn, { isRunning, isPressableWhileRunning = false, isEnabled, label, activeClass, tooltipText }) {
  if (!btn) return;
  btn.textContent = label;
  if (isRunning) {
    btn.className = isPressableWhileRunning ? `seg-btn ${activeClass} is-pressable` : `seg-btn ${activeClass}`;
    btn.setAttribute("aria-disabled", isPressableWhileRunning ? "false" : "true");
    btn.setAttribute("aria-pressed", "true");
    btn.removeAttribute("data-tooltip");
  } else if (isEnabled) {
    btn.className = "seg-btn";
    btn.setAttribute("aria-disabled", "false");
    btn.setAttribute("aria-pressed", "false");
    btn.removeAttribute("data-tooltip");
  } else {
    btn.className = "seg-btn seg-btn-disabled";
    btn.setAttribute("aria-disabled", "true");
    btn.setAttribute("aria-pressed", "false");
    btn.setAttribute("data-tooltip", tooltipText);
  }
}

export function initDashboard(getState) {
  getStateRef = getState;

  $("btn-banner-vallox-info")?.addEventListener("click", () => {
    activateTab("baos");
  });

  $("btn-vent-home").addEventListener("click", () => setVentilationMode(true));
  $("btn-vent-away").addEventListener("click", () => setVentilationMode(false));

  $("btn-vent-boost")?.addEventListener("click", async () => {
    if (ventActionInFlight) return;
    const boost = getStateRef()?.apartment?.boost;
    const bState = boost?.state || "DISABLED";
    if (bState === "RUNNING") {
      if (!boost?.canExtend || !(boost?.extendMinutes > 0)) {
        return;
      }
      ventActionInFlight = true;
      const added = boost.extendMinutes;
      try {
        const res = await apiPost("/api/apartment/boost/extend", {});
        toast(`Extended Boost +${added}min (${res.remainingMinutes}min left)`);
      } catch (e) {
        toast(e.message, "err");
      } finally {
        ventActionInFlight = false;
      }
      return;
    }
    if (bState !== "ENABLED") {
      toast(`Boost disabled: ${boost?.disabledReason || "Vallox ventilation data is missing"}`, "err");
      return;
    }
    ventActionInFlight = true;
    try {
      const res = await apiPost("/api/apartment/boost", {});
      toast(`Started Boost ${res.remainingMinutes || 25}min on Vallox`);
    } catch (e) {
      toast(e.message, "err");
    } finally {
      ventActionInFlight = false;
    }
  });

  $("btn-vent-cooling").addEventListener("click", async () => {
    if (ventActionInFlight) return;
    const cooling = getStateRef()?.apartment?.cooling;
    const cState = cooling?.state || "DISABLED";
    if (cState === "RUNNING") {
      if (!cooling?.canExtend || !(cooling?.extendMinutes > 0)) {
        // Not pressable when extend conditions are not met or already at max 59min
        return;
      }
      ventActionInFlight = true;
      const added = cooling.extendMinutes;
      try {
        const res = await apiPost("/api/apartment/cooling/extend", {});
        toast(`Extended Cooling +${added}min (${res.remainingMinutes}min left)`);
      } catch (e) {
        toast(e.message, "err");
      } finally {
        ventActionInFlight = false;
      }
      return;
    }
    if (cState !== "ENABLED") {
      const reasons = cooling?.disabledReasons?.length
        ? cooling.disabledReasons.join(" · ")
        : "Cooling conditions are not met";
      toast(`Cooling disabled: ${reasons}`, "err");
      return;
    }
    ventActionInFlight = true;
    try {
      const res = await apiPost("/api/apartment/cooling", {});
      toast(`Started Cooling ${res.remainingMinutes || 25}min on Vallox`);
    } catch (e) {
      toast(e.message, "err");
    } finally {
      ventActionInFlight = false;
    }
  });

  $("btn-vent-fireplace")?.addEventListener("click", async () => {
    if (ventActionInFlight) return;
    const fp = getStateRef()?.apartment?.fireplace;
    const fpState = fp?.state || "DISABLED";
    if (fpState === "RUNNING") {
      return;
    }
    if (fpState !== "ENABLED") {
      toast(`Fireplace disabled: ${fp?.disabledReason || "Vallox ventilation data is missing"}`, "err");
      return;
    }
    ventActionInFlight = true;
    try {
      const res = await apiPost("/api/apartment/fireplace", {});
      toast(`Started ${res.buttonLabel || "Fireplace"} on Vallox`);
    } catch (e) {
      toast(e.message, "err");
    } finally {
      ventActionInFlight = false;
    }
  });
}

function formatAutoCo2Tooltip(co2Auto) {
  if (!co2Auto?.enabled) return null;
  if (co2Auto.paused) {
    if (co2Auto.pauseReason === "offline") {
      return "Auto CO₂ paused: Vallox is offline";
    }
    if (co2Auto.pauseReason === "fireplace") {
      return "Auto CO₂ paused: Fireplace mode is active";
    }
    if (co2Auto.pauseReason === "cooling") {
      return "Auto CO₂ paused: Cooling mode is active";
    }
    if (co2Auto.pauseReason === "manual") {
      const mins = co2Auto.manualPauseRemainingMinutes || 1;
      return `Auto CO₂ paused: Manual override (${mins} min left)`;
    }
    return "Auto CO₂ paused";
  }
  return [
    "Auto CO₂ active:",
    "• Away < 450 ppm",
    "• Home ≥ 480 ppm (from Away) or < 760 ppm (from Boost)",
    "• Boost > 800 ppm (27 min, +25 min below 5 min if ≥ 760 ppm)"
  ].join("\n");
}

export function formatValloxBanners(vallox = {}, mode = "live", valloxOnline = true) {
  const data = vallox && typeof vallox === "object" ? vallox : {};
  const online = Boolean(valloxOnline);
  const isDemo = mode === "demo";
  const showFault = online && Boolean(data.hasActiveFault);
  const showFilter = isDemo || (online && Boolean(data.filterChangeDue));
  const nextDate = typeof data.filterNextChangeDate === "string" && data.filterNextChangeDate.trim()
    ? data.filterNextChangeDate.trim()
    : null;
  const filterDescription = nextDate
    ? `Filter change date (${nextDate}) has passed. Please replace the ventilation filters.`
    : "The filter change date has passed. Please replace the ventilation filters.";
  const faultDescription = "A ventilation unit fault is active. See Fault Diagnostics in the Info tab for details.";
  return {
    showFault,
    showFilter,
    showContainer: showFault || showFilter,
    faultDescription,
    filterDescription
  };
}

function renderValloxBanners(vallox, mode, valloxOnline) {
  const container = $("home-alert-banners");
  const faultBanner = $("banner-vallox-fault");
  const filterBanner = $("banner-vallox-filter");
  if (!container && !faultBanner && !filterBanner) return;

  const info = formatValloxBanners(vallox, mode, valloxOnline);
  if (faultBanner) {
    faultBanner.classList.toggle("hidden", !info.showFault);
    const faultDesc = $("banner-vallox-fault-desc");
    if (faultDesc) {
      faultDesc.textContent = info.faultDescription;
    }
  }
  if (filterBanner) {
    filterBanner.classList.toggle("hidden", !info.showFilter);
    const filterDesc = $("banner-vallox-filter-desc");
    if (filterDesc) {
      filterDesc.textContent = info.filterDescription;
    }
  }
  if (container) {
    container.classList.toggle("hidden", !info.showContainer);
  }
}

export function calcVentFanLevel(fanSpeedPct, valloxOnline = true) {
  if (!valloxOnline || typeof fanSpeedPct !== "number" || !Number.isFinite(fanSpeedPct)) {
    return 0;
  }
  if (fanSpeedPct < 40) return 1;
  if (fanSpeedPct <= 55) return 2;
  return 3;
}

export function calcSegmentFillCount(value, min = TEMP_MIN, max = TEMP_MAX, count = SEG_METER_COUNT) {
  if (typeof value !== "number" || !Number.isFinite(value) || max <= min || count <= 0) return 0;
  return Math.max(0, Math.min(count, Math.round(((value - min) / (max - min)) * count)));
}

function renderSegMeterCells(count = SEG_METER_COUNT) {
  let html = "";
  for (let i = 0; i < count; i++) {
    html += `<span class="seg-meter-cell" data-seg-idx="${i}"></span>`;
  }
  return html;
}

function updateSegMeter(card, value, isHeating) {
  const meter = card?.querySelector?.('[data-field="segMeter"]');
  if (!meter) return;
  const filled = calcSegmentFillCount(value);
  meter.classList.toggle("is-heat", Boolean(isHeating));
  meter.setAttribute("data-filled", String(filled));
  const cells = meter.children || [];
  for (let i = 0; i < cells.length; i++) {
    cells[i].classList.toggle("is-lit", i < filled);
  }
}

export function renderApartment(apt, vallox, mode, co2) {
  if (apt.title) {
    document.title = apt.title;
  }

  const resolvedVallox = vallox !== undefined ? vallox : getStateRef()?.connections?.vallox;
  const resolvedMode = mode !== undefined ? mode : getStateRef()?.mode;
  const resolvedCo2 = co2 !== undefined ? co2 : getStateRef()?.connections?.co2;
  const valloxOnline = isValloxConnected(apt, resolvedVallox);
  renderValloxBanners(resolvedVallox, resolvedMode, valloxOnline);

  const fanEl = $("vent-stat-fan");
  if (fanEl) {
    const fanPct = resolvedVallox?.fanSpeedPct;
    const fanLevel = calcVentFanLevel(fanPct, valloxOnline);
    fanEl.setAttribute("data-level", String(fanLevel));
    const icons = fanEl.children || [];
    for (let i = 0; i < icons.length; i++) {
      icons[i].classList.toggle("is-active", i < fanLevel);
    }
    if (fanLevel > 0) {
      const pctLabel = `Fan: ${Math.round(fanPct)}%`;
      fanEl.setAttribute("data-tooltip", pctLabel);
      fanEl.setAttribute("aria-label", pctLabel);
    } else {
      fanEl.removeAttribute("data-tooltip");
      fanEl.setAttribute("aria-label", "Fan: —");
    }
  }
  const outEl = $("vent-stat-out");
  if (outEl) {
    const outTemp = resolvedVallox?.outdoorAirTempC;
    outEl.textContent = valloxOnline && typeof outTemp === "number" && Number.isFinite(outTemp)
      ? `OUT:${outTemp.toFixed(1)}°C`
      : "OUT:—";
  }
  const supEl = $("vent-stat-sup");
  if (supEl) {
    const supTemp = resolvedVallox?.supplyAirTempC;
    supEl.textContent = valloxOnline && typeof supTemp === "number" && Number.isFinite(supTemp)
      ? `SUP:${supTemp.toFixed(1)}°C`
      : "SUP:—";
  }
  const co2El = $("vent-stat-co2");
  if (co2El) {
    const ppm = resolvedCo2?.co2Ppm;
    const hasCo2 = typeof ppm === "number" && Number.isFinite(ppm);
    co2El.textContent = hasCo2 ? `CO2:${Math.round(ppm)}PPM` : "CO2:—";
    co2El.classList.toggle("is-live", hasCo2);
  }

  const cooling = apt.cooling || {
    state: "DISABLED",
    buttonLabel: "Cooling 25min",
    disabledReasons: []
  };
  const boost = apt.boost || {
    state: "DISABLED",
    buttonLabel: "Boost 25min",
    disabledReason: "Vallox ventilation data is missing",
    canExtend: false,
    extendMinutes: 0
  };
  const fireplace = apt.fireplace || {
    state: "DISABLED",
    buttonLabel: "Fireplace",
    disabledReason: "Vallox ventilation data is missing"
  };
  const isCoolingRunning = valloxOnline && cooling.state === "RUNNING";
  const isBoostRunning = valloxOnline && !isCoolingRunning && boost.state === "RUNNING";
  const isFireplaceRunning = valloxOnline && !isCoolingRunning && !isBoostRunning && fireplace.state === "RUNNING";

  const ventCard = $("vent-card");
  if (ventCard) {
    ventCard.classList.toggle("heating-on", apt.ventilationHeating === true);
  }
  const ventHeatPill = $("vent-heating-pill");
  if (ventHeatPill) {
    if (apt.ventilationHeating === true) {
      setPill(ventHeatPill, "pill-heat", "HEATER: ON");
    } else if (apt.ventilationHeating === false) {
      setPill(ventHeatPill, "pill-idle hidden", "IDLE");
    } else {
      setPill(ventHeatPill, "pill-muted", "HEATER: —");
    }
  }

  const co2Auto = apt.co2Auto || { enabled: false, paused: false };
  const autoEnabled = Boolean(co2Auto.enabled);
  const autoPaused = autoEnabled && Boolean(co2Auto.paused);
  const ventAutoPill = $("vent-auto-pill");
  if (ventAutoPill) {
    if (autoEnabled) {
      const pillLabel = co2Auto.pillLabel || (autoPaused ? "Auto (Paused)" : "Auto");
      setPill(ventAutoPill, autoPaused ? "pill-auto pill-auto-paused" : "pill-auto", pillLabel);
      const tip = formatAutoCo2Tooltip(co2Auto);
      if (tip) {
        ventAutoPill.setAttribute("data-tooltip", tip);
      } else {
        ventAutoPill.removeAttribute("data-tooltip");
      }
    } else {
      ventAutoPill.className = "pill pill-auto hidden";
      ventAutoPill.textContent = "Auto";
      ventAutoPill.removeAttribute("data-tooltip");
    }
  }
  const ventSegmented = $("vent-mode-segmented");
  if (ventSegmented) {
    ventSegmented.classList.toggle("auto-controlled", autoEnabled);
    ventSegmented.classList.toggle("auto-paused", autoPaused);
  }

  renderVentModeBtn($("btn-vent-home"), isVentilationModeActive(apt, true, valloxOnline), "active-home", valloxOnline, "Home");
  renderVentModeBtn($("btn-vent-away"), isVentilationModeActive(apt, false, valloxOnline), "active-away", valloxOnline, "Away");

  renderVentActionBtn($("btn-vent-boost"), {
    isRunning: isBoostRunning,
    isPressableWhileRunning: isBoostRunning && Boolean(boost.canExtend) && (boost.extendMinutes || 0) > 0,
    isEnabled: valloxOnline && boost.state === "ENABLED",
    label: boost.buttonLabel || "Boost 25min",
    activeClass: "active-boost",
    tooltipText: `Boost disabled:\n• ${boost.disabledReason || "Vallox ventilation data is missing"}`
  });

  const coolingReasons = cooling.disabledReasons?.length
    ? cooling.disabledReasons.map((r) => `• ${r}`).join("\n")
    : "• Cooling conditions not met";
  renderVentActionBtn($("btn-vent-cooling"), {
    isRunning: isCoolingRunning,
    isPressableWhileRunning: isCoolingRunning && Boolean(cooling.canExtend) && (cooling.extendMinutes || 0) > 0,
    isEnabled: valloxOnline && cooling.state === "ENABLED",
    label: cooling.buttonLabel || "Cooling 25min",
    activeClass: "active-cooling",
    tooltipText: `Cooling disabled:\n${coolingReasons}`
  });

  renderVentActionBtn($("btn-vent-fireplace"), {
    isRunning: isFireplaceRunning,
    isEnabled: valloxOnline && fireplace.state === "ENABLED",
    label: fireplace.buttonLabel || "Fireplace",
    activeClass: "active-fireplace",
    tooltipText: `Fireplace disabled:\n• ${fireplace.disabledReason || "Vallox ventilation data is missing"}`
  });
  refreshActiveTooltip();
}

export function renderRooms(rooms) {
  const grid = $("rooms-grid");
  for (const room of rooms) {
    let card = grid.querySelector(`[data-room="${escapeSelectorVal(room.id)}"]`);
    if (!card) {
      card = createRoomCard(room);
      grid.appendChild(card);
    }
    updateRoomCard(card, room);
  }
}

function createRoomCard(room) {
  const card = document.createElement("article");
  card.className = "card room-card";
  card.dataset.room = room.id;

  const floorHtml = room.hasFloorSensor ? `
    <div class="temp-box floor-box">
      <div class="temp-label"><span>FLR_T</span></div>
      <div class="temp-val"><span data-field="floorTemp">—</span><span class="unit">°C</span></div>
    </div>
  ` : "";

  card.innerHTML = `
    <div class="card-head room-card-head">
      <div>
        <div class="room-title">
          <h3 data-field="roomName">${escapeHtml(room.name)}</h3>
        </div>
      </div>
      <span data-field="heatingPill" class="pill pill-idle">—</span>
    </div>

    <div class="room-climate">
      <div class="temps-row ${room.hasFloorSensor ? "dual" : ""}">
        <div class="temp-box air-box">
          <div class="temp-label"><span>AIR_T</span></div>
          <div class="temp-val"><span data-field="airTemp">—</span><span class="unit">°C</span></div>
        </div>
        ${floorHtml}
      </div>

      <div class="setpoint-box">
        <div class="setpoint-head">
          <span class="temp-label">SETPOINT</span>
          <div class="setpoint-num"><span data-field="setpoint">—</span>°C</div>
        </div>
        <div class="seg-meter-wrap">
          <div class="seg-meter" data-field="segMeter" aria-hidden="true">${renderSegMeterCells(SEG_METER_COUNT)}</div>
          <input class="seg-meter-input" type="range" min="${TEMP_MIN}" max="${TEMP_MAX}" step="0.5" value="21" data-field="slider" aria-label="${escapeHtml(room.name)} temperature setpoint">
        </div>
      </div>
    </div>

    <div class="room-actions-row" role="group" aria-label="${escapeHtml(room.name)} controls">
      <button class="room-act-btn" data-action="step-down" type="button" aria-label="Decrease setpoint">−0.5</button>
      <button class="room-act-btn" data-action="step-up" type="button" aria-label="Increase setpoint">+0.5</button>
      <button class="seg-btn" data-action="home" type="button">Home</button>
      <button class="seg-btn" data-action="away" type="button">Away</button>
    </div>
  `;

  card.querySelector('[data-action="home"]').addEventListener("click", () => sendRoomMode(room.id, true));
  card.querySelector('[data-action="away"]').addEventListener("click", () => sendRoomMode(room.id, false));
  card.querySelector('[data-action="step-down"]').addEventListener("click", () => stepSetpoint(room.id, -0.5));
  card.querySelector('[data-action="step-up"]').addEventListener("click", () => stepSetpoint(room.id, 0.5));

  const slider = card.querySelector('[data-field="slider"]');
  let releaseTimerId = null;
  let globalReleaseBound = false;
  const clearReleaseTimer = () => {
    if (releaseTimerId !== null) {
      clearTimeout(releaseTimerId);
      releaseTimerId = null;
    }
  };
  const unbindGlobalRelease = () => {
    if (!globalReleaseBound) return;
    globalReleaseBound = false;
    window.removeEventListener("pointerup", scheduleReleaseWithoutCommit);
    window.removeEventListener("pointercancel", releaseSliderWithoutCommit);
  };
  function releaseSliderWithoutCommit() {
    clearReleaseTimer();
    unbindGlobalRelease();
    if (!activeSliders.delete(room.id)) return;
    if (!pendingSetpoints.has(room.id)) {
      const latest = (getStateRef()?.rooms || []).find((r) => r.id === room.id);
      if (latest) {
        updateRoomCard(card, latest);
      }
    }
  }
  function scheduleReleaseWithoutCommit() {
    clearReleaseTimer();
    unbindGlobalRelease();
    // Defer past pointerup/touchend -> change so committed drags set pendingSetpoints first.
    releaseTimerId = setTimeout(releaseSliderWithoutCommit, 0);
  }
  const bindGlobalRelease = () => {
    if (globalReleaseBound) return;
    globalReleaseBound = true;
    window.addEventListener("pointerup", scheduleReleaseWithoutCommit, { passive: true });
    window.addEventListener("pointercancel", releaseSliderWithoutCommit, { passive: true });
  };
  slider.addEventListener("pointerdown", () => {
    clearReleaseTimer();
    cancelPendingSetpoint(room.id);
    activeSliders.add(room.id);
    bindGlobalRelease();
  });
  slider.addEventListener("touchstart", () => {
    clearReleaseTimer();
    cancelPendingSetpoint(room.id);
    activeSliders.add(room.id);
    bindGlobalRelease();
  }, { passive: true });
  slider.addEventListener("input", () => {
    clearReleaseTimer();
    activeSliders.add(room.id);
    const val = Number(slider.value);
    card.querySelector('[data-field="setpoint"]').textContent = val.toFixed(1);
    updateSegMeter(card, val, card.classList.contains("heating-on"));
  });
  slider.addEventListener("change", () => {
    clearReleaseTimer();
    unbindGlobalRelease();
    const val = Number(slider.value);
    const reqId = ++nextSetpointReqId;
    cancelPendingSetpoint(room.id);
    pendingSetpoints.set(room.id, { value: val, timerId: null, reqId, committed: false });
    card.querySelector(".setpoint-num")?.classList.add("is-pending");
    activeSliders.delete(room.id);
    sendRoomSetpoint(room.id, val, reqId);
  });
  slider.addEventListener("pointerup", scheduleReleaseWithoutCommit);
  slider.addEventListener("pointercancel", releaseSliderWithoutCommit);
  slider.addEventListener("touchend", scheduleReleaseWithoutCommit, { passive: true });
  slider.addEventListener("touchcancel", releaseSliderWithoutCommit, { passive: true });
  slider.addEventListener("blur", releaseSliderWithoutCommit);

  return card;
}

function updateRoomCard(card, room) {
  card.querySelector('[data-field="roomName"]').textContent = room.name;

  const isHeating = room.heating === true;
  card.classList.toggle("heating-on", isHeating);
  card.classList.toggle("room-away", room.home === false);

  const heatPill = card.querySelector('[data-field="heatingPill"]');
  if (room.heating === true) {
    setPill(heatPill, "pill-heat", "VALVE:OPEN");
  } else if (room.heating === false) {
    setPill(heatPill, "pill-idle hidden", "IDLE");
  } else {
    setPill(heatPill, "pill-muted", "VALVE:—");
  }

  const homeBtn = card.querySelector('[data-action="home"]');
  const awayBtn = card.querySelector('[data-action="away"]');
  renderModeBtn(homeBtn, room.home === true, "active-home");
  renderModeBtn(awayBtn, room.home === false, "active-away");

  card.querySelector('[data-field="airTemp"]').textContent = fmtTemp(room.airTemp);
  if (room.hasFloorSensor) {
    card.querySelector('[data-field="floorTemp"]').textContent = fmtTemp(room.floorTemp);
    const hasAir = typeof room.airTemp === "number" && Number.isFinite(room.airTemp);
    const hasFloor = typeof room.floorTemp === "number" && Number.isFinite(room.floorTemp);
    const airDisplay = hasAir ? Number(room.airTemp.toFixed(1)) : null;
    const floorDisplay = hasFloor ? Number(room.floorTemp.toFixed(1)) : null;
    const showFloor = hasFloor && (!hasAir || room.floorTemp > room.airTemp);
    const airMuted = hasFloor && (!hasAir || airDisplay < floorDisplay);
    const floorMuted = hasAir && (!hasFloor || floorDisplay < airDisplay);
    card.querySelector(".temps-row")?.classList.toggle("mobile-show-floor", showFloor);
    card.querySelector(".room-climate")?.classList.toggle("mobile-show-floor", showFloor);
    card.querySelector(".air-box")?.classList.toggle("is-muted", airMuted);
    card.querySelector(".floor-box")?.classList.toggle("is-muted", floorMuted);
  }

  const pending = pendingSetpoints.get(room.id);
  if (pending?.committed && typeof room.setpoint === "number" && Math.abs(room.setpoint - pending.value) < 0.05) {
    cancelPendingSetpoint(room.id);
  }

  if (!activeSliders.has(room.id) && !pendingSetpoints.has(room.id)) {
    card.querySelector('[data-field="setpoint"]').textContent = fmtTemp(room.setpoint);
    card.querySelector(".setpoint-num")?.classList.remove("is-pending");
    if (typeof room.setpoint === "number") {
      const clamped = Math.min(TEMP_MAX, Math.max(TEMP_MIN, room.setpoint));
      const slider = card.querySelector('[data-field="slider"]');
      if (slider) slider.value = clamped;
      updateSegMeter(card, clamped, isHeating);
    } else {
      updateSegMeter(card, null, isHeating);
    }
  } else {
    const meterVal = pending?.value ?? Number(card.querySelector('[data-field="slider"]')?.value);
    updateSegMeter(card, meterVal, isHeating);
  }
}

async function sendRoomMode(roomId, home) {
  if (roomModeInFlight.has(roomId)) return;
  const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
  if (room?.home === home) return;
  roomModeInFlight.add(roomId);
  try {
    await apiPost(`/api/rooms/${encodeURIComponent(roomId)}/mode`, { home });
    toast(`${roomId} set to ${home ? "Home" : "Away"}`);
  } catch (e) {
    toast(e.message, "err");
  } finally {
    roomModeInFlight.delete(roomId);
  }
}

function cancelPendingSetpoint(roomId) {
  const entry = pendingSetpoints.get(roomId);
  if (entry) {
    if (entry.timerId != null) clearTimeout(entry.timerId);
    pendingSetpoints.delete(roomId);
  }
  const card = findRoomCard(roomId);
  card?.querySelector(".setpoint-num")?.classList.remove("is-pending");
}

async function sendRoomSetpoint(roomId, value, reqId) {
  const rounded = Math.round(value * 10) / 10;
  let succeeded = false;
  try {
    await apiPost(`/api/rooms/${encodeURIComponent(roomId)}/setpoint`, { value: rounded });
    succeeded = true;
    toast(`${roomId} setpoint -> ${rounded.toFixed(1)} °C`);
  } catch (e) {
    toast(e.message, "err");
    // Re-sync displayed setpoint from latest known state on failure
    const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
    const card = findRoomCard(roomId);
    const cur = pendingSetpoints.get(roomId);
    if (card && room && (!cur || cur.reqId === reqId)) {
      card.querySelector('[data-field="setpoint"]').textContent = fmtTemp(room.setpoint);
      if (typeof room.setpoint === "number") {
        const clamped = Math.min(TEMP_MAX, Math.max(TEMP_MIN, room.setpoint));
        card.querySelector('[data-field="slider"]').value = clamped;
        updateSegMeter(card, clamped, room.heating === true);
      }
    }
  } finally {
    const entry = pendingSetpoints.get(roomId);
    if (entry && entry.reqId === reqId) {
      if (succeeded) {
        // Hold briefly until SSE confirms the committed setpoint so an in-flight older SSE snapshot doesn't flicker.
        entry.committed = true;
        entry.timerId = setTimeout(() => {
          const cur = pendingSetpoints.get(roomId);
          if (cur && cur.reqId === reqId) {
            cancelPendingSetpoint(roomId);
            const latest = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
            const card = findRoomCard(roomId);
            if (card && latest) updateRoomCard(card, latest);
          }
        }, COMMIT_GRACE_MS);
      } else {
        cancelPendingSetpoint(roomId);
      }
    }
  }
}

function stepSetpoint(roomId, delta) {
  const state = getStateRef();
  if (!state) return;
  const room = (state.rooms || []).find((r) => r.id === roomId);
  const existing = pendingSetpoints.get(roomId);
  const current = existing
    ? existing.value
    : (typeof room?.setpoint === "number" ? room.setpoint : 21.0);
  const next = Math.min(TEMP_MAX, Math.max(TEMP_MIN, Math.round((current + delta) * 2) / 2));

  if (existing && existing.timerId != null) {
    clearTimeout(existing.timerId);
  }

  const card = findRoomCard(roomId);
  if (card) {
    card.querySelector('[data-field="setpoint"]').textContent = next.toFixed(1);
    card.querySelector(".setpoint-num")?.classList.add("is-pending");
    const slider = card.querySelector('[data-field="slider"]');
    if (slider) slider.value = String(next);
    updateSegMeter(card, next, card.classList.contains("heating-on"));
  }

  const reqId = ++nextSetpointReqId;
  const timerId = setTimeout(() => {
    const cur = pendingSetpoints.get(roomId);
    if (!cur || cur.reqId !== reqId) return;
    cur.timerId = null;
    sendRoomSetpoint(roomId, cur.value, reqId);
  }, STEPPER_DEBOUNCE_MS);
  pendingSetpoints.set(roomId, { value: next, timerId, reqId });
}
