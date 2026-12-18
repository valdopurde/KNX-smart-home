import { apiPost } from "./core/api.js";
import { $, activateTab, clampPct, escapeHtml, fmtTemp, isFiniteNum, setPill, TEMP_MAX, TEMP_MIN, toast } from "./core/dom.js";
import { renderMechTitleHtml, updateMechTitle } from "./core/mech-font.js";
import { refreshActiveTooltip } from "./core/tooltips.js";

const STEPPER_DEBOUNCE_MS = 700;
const COMMIT_GRACE_MS = 1200;
const SEG_METER_COUNT = 16;

const LCD_SEG_POLYS = {
  a: "5.2,2.2 22.8,2.2 19.8,6.2 8.2,6.2",
  b: "23.8,3.2 25.8,5.2 25.8,20.8 23.2,22.2 20.8,19.8 20.8,7.0",
  c: "23.2,23.8 25.8,25.2 25.8,40.8 23.8,42.8 20.8,39.0 20.8,26.2",
  d: "8.2,39.8 19.8,39.8 22.8,43.8 5.2,43.8",
  e: "4.8,23.8 7.2,26.2 7.2,39.0 4.2,42.8 2.2,40.8 2.2,25.2",
  f: "4.2,3.2 7.2,7.0 7.2,19.8 4.8,22.2 2.2,20.8 2.2,5.2",
  g: "6.0,23.0 8.5,20.7 19.5,20.7 22.0,23.0 19.5,25.3 8.5,25.3"
};
const LCD_SEG_KEYS = ["a", "b", "c", "d", "e", "f", "g"];
const LCD_DIGIT_MAP = {
  "0": "abcdef",
  "1": "bc",
  "2": "abdeg",
  "3": "abcdg",
  "4": "bcfg",
  "5": "acdfg",
  "6": "acdefg",
  "7": "abc",
  "8": "abcdefg",
  "9": "abcdfg",
  "-": "g",
  " ": ""
};
const LCD_UNIT_SVG = `<svg class="seg-unit" viewBox="0 0 32 46" aria-hidden="true"><path class="seg-lit" fill-rule="evenodd" d="M2,4 H10 V12 H2 Z M4.5,6.5 H7.5 V9.5 H4.5 Z"/><polygon class="seg-lit" points="14.5,6 28.5,6 26.2,9.5 16.8,9.5"/><polygon class="seg-lit" points="16.8,38.5 26.2,38.5 28.5,42 14.5,42"/><polygon class="seg-lit" points="13.8,7.2 16.6,10.4 16.6,22.2 14.4,23.5 12,22 12,9"/><polygon class="seg-lit" points="14.4,24.5 16.6,25.8 16.6,37.6 13.8,40.8 12,39 12,26"/></svg>`;
const LCD_PRESENCE_BOX_PATH = "M7.5,25.5 H1.5 V1.5 H25.5 V25.5 H19.5";
const LCD_PRESENCE_MAN_SVG = `<circle cx="13.5" cy="8.4" r="2.1"/>`
  + `<path d="M10.8,11.6 H16.2 C16.9,11.6 17.4,12.1 17.4,12.8 V18.2 H16.0 V13.7 H15.5 V20.0 H15.3 V30.0 H14.0 V20.9 H13.0 V30.0 H11.7 V20.0 H11.5 V13.7 H11.0 V18.2 H9.6 V12.8 C9.6,12.1 10.1,11.6 10.8,11.6 Z"/>`;

const activeSliders = new Set();
const pendingSetpoints = new Map(); // roomId -> { value: number, timerId: number | null, reqId: number, committed?: boolean }
const roomModeInFlight = new Set();
let ventActionInFlight = false;
let nextSetpointReqId = 0;
let nextJogGradId = 0;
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
  updateMechTitle($("vent-card-title"), "VENTILATSIOON");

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
  const adjustMode = typeof data.supplyHeatingAdjustMode === "number" && Number.isFinite(data.supplyHeatingAdjustMode)
    ? data.supplyHeatingAdjustMode
    : null;
  const showAdjust = online && adjustMode != null && adjustMode !== 0;
  const adjustLabel = typeof data.supplyHeatingAdjustModeLabel === "string" && data.supplyHeatingAdjustModeLabel.trim()
    ? data.supplyHeatingAdjustModeLabel.trim()
    : (adjustMode === 1 ? "Extract air" : (adjustMode === 2 ? "Cooling" : (adjustMode != null ? `Mode ${adjustMode}` : "Unknown")));
  const nextDate = typeof data.filterNextChangeDate === "string" && data.filterNextChangeDate.trim()
    ? data.filterNextChangeDate.trim()
    : null;
  const filterDescription = nextDate
    ? `Filter change date (${nextDate}) has passed. Please replace the ventilation filters.`
    : "The filter change date has passed. Please replace the ventilation filters.";
  const faultDescription = "A ventilation unit fault is active. See Fault Diagnostics in the Info tab for details.";
  const adjustDescription = `Heating adjustment is set to ${adjustLabel} instead of Supply air. Switch it back to Supply air on Vallox.`;
  const adjustMobileDescription = `Set to ${adjustLabel} (expected Supply air)`;
  return {
    showFault,
    showFilter,
    showAdjust,
    showContainer: showFault || showFilter || showAdjust,
    faultDescription,
    filterDescription,
    adjustDescription,
    adjustMobileDescription
  };
}

function renderValloxBanners(vallox, mode, valloxOnline) {
  const container = $("home-alert-banners");
  const faultBanner = $("banner-vallox-fault");
  const filterBanner = $("banner-vallox-filter");
  const adjustBanner = $("banner-vallox-adjust");
  if (!container && !faultBanner && !filterBanner && !adjustBanner) return;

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
  if (adjustBanner) {
    adjustBanner.classList.toggle("hidden", !info.showAdjust);
    const adjustDesc = $("banner-vallox-adjust-desc");
    if (adjustDesc) {
      adjustDesc.textContent = info.adjustDescription;
    }
    const adjustMobileDesc = $("banner-vallox-adjust-desc-mobile");
    if (adjustMobileDesc) {
      adjustMobileDesc.textContent = info.adjustMobileDescription;
    }
  }
  if (container) {
    container.classList.toggle("hidden", !info.showContainer);
  }
}

function clampRoundedPct(value) {
  return clampPct(Math.round(value));
}

export function calcEffectiveVentFanPct(vallox, apt = null) {
  if (!vallox || typeof vallox !== "object") {
    return null;
  }
  const hasExtraTimer = isFiniteNum(vallox.extraTimerMinutes);
  const isCooling = (hasExtraTimer && vallox.extraTimerMinutes > 0)
    || (!hasExtraTimer && apt?.cooling?.state === "RUNNING");
  if (isCooling) {
    if (isFiniteNum(vallox.extraSupplyFanPct) && isFiniteNum(vallox.extraExtractFanPct)) {
      return clampRoundedPct((vallox.extraSupplyFanPct + vallox.extraExtractFanPct) / 2);
    }
    return isFiniteNum(vallox.fanSpeedPct) ? clampRoundedPct(vallox.fanSpeedPct) : null;
  }

  const hasBoostSignal = isFiniteNum(vallox.boostTimerMinutes) || typeof vallox.boostActive === "boolean";
  const isBoost = (isFiniteNum(vallox.boostTimerMinutes) && vallox.boostTimerMinutes > 0)
    || vallox.boostActive === true
    || (!hasBoostSignal && apt?.boost?.state === "RUNNING");
  if (isBoost) {
    if (isFiniteNum(vallox.boostSpeedPct)) {
      return clampRoundedPct(vallox.boostSpeedPct);
    }
    return isFiniteNum(vallox.fanSpeedPct) ? clampRoundedPct(vallox.fanSpeedPct) : null;
  }

  const hasFireplaceSignal = isFiniteNum(vallox.fireplaceTimerMinutes) || typeof vallox.fireplaceActive === "boolean";
  const isFireplace = (isFiniteNum(vallox.fireplaceTimerMinutes) && vallox.fireplaceTimerMinutes > 0)
    || vallox.fireplaceActive === true
    || (!hasFireplaceSignal && apt?.fireplace?.state === "RUNNING");
  if (isFireplace) {
    if (isFiniteNum(vallox.fireplaceSupplyFanPct) && isFiniteNum(vallox.fireplaceExtractFanPct)) {
      return clampRoundedPct((vallox.fireplaceSupplyFanPct - vallox.fireplaceExtractFanPct) * 1.3);
    }
    return isFiniteNum(vallox.fanSpeedPct) ? clampRoundedPct(vallox.fanSpeedPct) : null;
  }

  const hasState = isFiniteNum(vallox.state);
  const isAway = (hasState && vallox.state === 1)
    || (!hasState && apt?.ventilationHome === false);
  if (isAway) {
    if (isFiniteNum(vallox.awaySpeedPct)) {
      return clampRoundedPct(vallox.awaySpeedPct);
    }
    return isFiniteNum(vallox.fanSpeedPct) ? clampRoundedPct(vallox.fanSpeedPct) : null;
  }

  const isHome = (hasState && vallox.state === 0)
    || (!hasState && apt?.ventilationHome === true);
  if (isHome) {
    if (isFiniteNum(vallox.homeSpeedPct)) {
      return clampRoundedPct(vallox.homeSpeedPct);
    }
    return isFiniteNum(vallox.fanSpeedPct) ? clampRoundedPct(vallox.fanSpeedPct) : null;
  }

  return isFiniteNum(vallox.fanSpeedPct) ? clampRoundedPct(vallox.fanSpeedPct) : null;
}

export function calcVentFanLevel(fanSpeedPct, valloxOnline = true) {
  if (!valloxOnline || !isFiniteNum(fanSpeedPct)) {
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
    const fanPct = calcEffectiveVentFanPct(resolvedVallox, apt);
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

function renderLcdChar(ch) {
  if (ch === ".") {
    return `<svg class="seg-dot" viewBox="0 0 7 46" aria-hidden="true"><rect class="seg-lit" x="1.4" y="39.4" width="4.4" height="4.4"/></svg>`;
  }
  const lit = LCD_DIGIT_MAP[ch] ?? "";
  const polys = LCD_SEG_KEYS.map((k) => (
    `<polygon class="${lit.includes(k) ? "seg-lit" : "seg-ghost"}" points="${LCD_SEG_POLYS[k]}"/>`
  )).join("");
  return `<svg class="seg-digit" viewBox="0 0 28 46" aria-hidden="true">${polys}</svg>`;
}

export function renderLcdTempHtml(val) {
  const str = typeof val === "number" && Number.isFinite(val) ? val.toFixed(1) : "--.-";
  return str.split("").map(renderLcdChar).join("") + LCD_UNIT_SVG;
}

export function renderLcdPresenceHtml(homeState) {
  const homeCls = homeState === true ? "lcd-presence-lit" : "lcd-presence-ghost";
  const awayCls = homeState === false ? "lcd-presence-lit" : "lcd-presence-ghost";
  return `<svg class="lcd-presence-svg" viewBox="0 0 46 30.5" aria-hidden="true">`
    + `<path class="lcd-presence-box" d="${LCD_PRESENCE_BOX_PATH}"/>`
    + `<g class="lcd-presence-home ${homeCls}">${LCD_PRESENCE_MAN_SVG}</g>`
    + `<g class="lcd-presence-away ${awayCls}" transform="translate(27,0)">${LCD_PRESENCE_MAN_SVG}</g>`
    + `</svg>`;
}

function updateLcdPresence(el, homeState) {
  if (!el) return;
  const stateKey = homeState === true ? "home" : (homeState === false ? "away" : "unknown");
  const label = homeState === true ? "Mode: Home" : (homeState === false ? "Mode: Away" : "Mode: unavailable");
  el.setAttribute("aria-label", label);
  if (el.getAttribute("data-state") === stateKey && el.innerHTML) return;
  el.setAttribute("data-state", stateKey);
  el.innerHTML = renderLcdPresenceHtml(homeState);
}

function updateLcdTemp(el, val, sensorLabel) {
  if (!el) return;
  const hasVal = typeof val === "number" && Number.isFinite(val);
  const key = hasVal ? val.toFixed(1) : "--.-";
  el.setAttribute("aria-label", hasVal ? `${sensorLabel}: ${key} °C` : `${sensorLabel}: unavailable`);
  if (el.getAttribute("data-lcd-val") === key) return;
  el.setAttribute("data-lcd-val", key);
  el.innerHTML = renderLcdTempHtml(val);
}

function renderRoomModeButton(btn, homeState) {
  if (!btn) return;
  if (homeState === true) {
    btn.setAttribute("aria-checked", "true");
    btn.setAttribute("data-state", "home");
  } else if (homeState === false) {
    btn.setAttribute("aria-checked", "false");
    btn.setAttribute("data-state", "away");
  } else {
    btn.setAttribute("aria-checked", "false");
    btn.setAttribute("data-state", "unknown");
  }
}

function renderJogTriangleSvg(direction, gradId) {
  const isDown = direction === "down";
  const skirt = isDown ? "2,5 28,5 15,27" : "15,4.5 28,26.5 2,26.5";
  const face = isDown ? "2,2 28,2 15,23.5" : "15,2 28,23.5 2,23.5";
  const bevel = isDown
    ? `<line class="jog-tri-hi" x1="3.8" y1="3.2" x2="26.2" y2="3.2"/>`
    : `<polyline class="jog-tri-hi" points="4,22.2 15,4 26,22.2"/>`;
  return `<svg class="jog-tri-svg" viewBox="0 0 30 28" aria-hidden="true">`
    + `<defs><linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1">`
    + `<stop class="jog-stop-top" offset="0%"/>`
    + `<stop class="jog-stop-bot" offset="100%"/>`
    + `</linearGradient></defs>`
    + `<polygon class="jog-tri-skirt" points="${skirt}"/>`
    + `<polygon class="jog-tri-face" fill="url(#${gradId})" points="${face}"/>`
    + bevel
    + `</svg>`;
}

function renderRoundModeSvg(gradId) {
  return `<svg class="room-mode-svg" viewBox="0 0 30 28" aria-hidden="true">`
    + `<defs><linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1">`
    + `<stop class="jog-stop-top" offset="0%"/>`
    + `<stop class="jog-stop-bot" offset="100%"/>`
    + `</linearGradient></defs>`
    + `<circle class="room-mode-skirt" cx="15" cy="15.5" r="11.5"/>`
    + `<g class="room-mode-cap">`
    + `<circle class="room-mode-face" fill="url(#${gradId})" cx="15" cy="13" r="11.5"/>`
    + `<path class="room-mode-hi" d="M6.6,9.2 A9.8,9.8 0 0 1 23.4,9.2"/>`
    + `</g>`
    + `</svg>`;
}

function resolvePrimaryRoomTemp(room) {
  const hasAir = typeof room.airTemp === "number" && Number.isFinite(room.airTemp);
  if (!room.hasFloorSensor) {
    return { value: hasAir ? room.airTemp : null, label: "Air temperature" };
  }
  const hasFloor = typeof room.floorTemp === "number" && Number.isFinite(room.floorTemp);
  const airDisplay = hasAir ? Number(room.airTemp.toFixed(1)) : null;
  const floorDisplay = hasFloor ? Number(room.floorTemp.toFixed(1)) : null;
  const floorPrimary = hasFloor && (!hasAir || floorDisplay > airDisplay);
  if (floorPrimary) {
    return { value: room.floorTemp, label: "Floor temperature" };
  }
  return { value: hasAir ? room.airTemp : null, label: "Air temperature" };
}

function createRoomCard(room) {
  const card = document.createElement("article");
  card.className = "card room-card";
  card.dataset.room = room.id;

  const jogGradBase = `room-jog-cap-${++nextJogGradId}`;

  card.innerHTML = `
    <div class="card-head room-card-head">
      <div>
        <div class="room-title">
          <h3 class="mech-title" data-field="roomName" data-mech-text="${escapeHtml(room.name)}" aria-label="${escapeHtml(room.name)}">${renderMechTitleHtml(room.name)}</h3>
        </div>
      </div>
      <span data-field="heatingPill" class="pill pill-idle">—</span>
    </div>

    <div class="room-climate">
      <div class="temps-row lcd-screen">
        <div class="lcd-row">
          <div class="temp-box">
            <div class="lcd-digits is-slanted" data-field="airTemp" role="img" aria-label="Air temperature: unavailable">${renderLcdTempHtml(null)}</div>
          </div>
          <div class="lcd-presence" data-field="presence" data-state="unknown" role="img" aria-label="Mode: unavailable">${renderLcdPresenceHtml(null)}</div>
        </div>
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
      <div class="room-jog-well" role="group" aria-label="Adjust ${escapeHtml(room.name)} setpoint">
        <button class="room-jog-btn" data-action="step-down" type="button" aria-label="Decrease setpoint by 0.5">${renderJogTriangleSvg("down", `${jogGradBase}-d`)}</button>
        <button class="room-jog-btn" data-action="step-up" type="button" aria-label="Increase setpoint by 0.5">${renderJogTriangleSvg("up", `${jogGradBase}-u`)}</button>
      </div>
      <button class="room-mode-btn" data-action="mode-toggle" data-state="unknown" type="button" role="switch" aria-checked="false" aria-label="${escapeHtml(room.name)} Home or Away">${renderRoundModeSvg(`${jogGradBase}-m`)}</button>
    </div>
  `;

  card.querySelector('[data-action="mode-toggle"]').addEventListener("click", () => toggleRoomMode(room.id));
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
  updateMechTitle(card.querySelector('[data-field="roomName"]'), room.name);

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

  renderRoomModeButton(card.querySelector('[data-action="mode-toggle"]'), room.home);
  updateLcdPresence(card.querySelector('[data-field="presence"]'), room.home);

  const primaryTemp = resolvePrimaryRoomTemp(room);
  updateLcdTemp(card.querySelector('[data-field="airTemp"]'), primaryTemp.value, primaryTemp.label);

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

function toggleRoomMode(roomId) {
  const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
  return sendRoomMode(roomId, room?.home !== true);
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
