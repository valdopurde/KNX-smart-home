import { apiPost } from "../core/api.ts";
import { $, activateTab, clampPct, errorMessage, isFiniteNum, setPill, toast } from "../core/dom.ts";
import { updateMechTitle } from "../core/mech-font.ts";
import { refreshActiveTooltip } from "../core/tooltips.ts";

let ventActionInFlight = false;
let getStateRef: () => AppState | null = () => null;

function clampRoundedPct(value: number): number {
  return clampPct(Math.round(value));
}

function isValloxConnected(apt: ApartmentState | null | undefined, vallox: ValloxState | null | undefined): boolean {
  if (typeof vallox?.connected === "boolean") return vallox.connected;
  if (typeof apt?.valloxConnected === "boolean") return apt.valloxConnected;
  const connVallox = getStateRef()?.connections?.vallox;
  if (typeof connVallox?.connected === "boolean") return connVallox.connected;
  return true;
}

function isVentilationModeActive(
  apt: ApartmentState | null | undefined,
  home: boolean,
  valloxOnline = true
): boolean {
  if (!apt || !valloxOnline) return false;
  const hasOverride = apt.cooling?.state === "RUNNING"
    || apt.boost?.state === "RUNNING"
    || apt.fireplace?.state === "RUNNING";
  return !hasOverride && apt.ventilationHome === home;
}

function renderModeBtn(btn: HTMLElement | null, isActive: boolean, activeClass: string): void {
  if (!btn) return;
  btn.className = isActive ? `seg-btn ${activeClass}` : "seg-btn";
  btn.setAttribute("aria-disabled", isActive ? "true" : "false");
  btn.setAttribute("aria-pressed", isActive ? "true" : "false");
  btn.removeAttribute("data-tooltip");
}

function renderVentModeBtn(
  btn: HTMLElement | null,
  isActive: boolean,
  activeClass: string,
  valloxOnline: boolean,
  modeLabel: string
): void {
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

async function setVentilationMode(home: boolean): Promise<void> {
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
    toast(errorMessage(e), "err");
  } finally {
    ventActionInFlight = false;
  }
}

interface VentActionBtnState {
  isRunning: boolean;
  isPressableWhileRunning?: boolean;
  isEnabled: boolean;
  label: string;
  activeClass: string;
  tooltipText: string;
}

function renderVentActionBtn(
  btn: HTMLElement | null,
  { isRunning, isPressableWhileRunning = false, isEnabled, label, activeClass, tooltipText }: VentActionBtnState
): void {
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

export function initVentilation(getState: () => AppState | null): void {
  getStateRef = getState;
  updateMechTitle($("vent-card-title"), "VENTILATSIOON");

  $("btn-banner-vallox-info")?.addEventListener("click", () => {
    activateTab("baos");
  });
  $("btn-banner-finetune-timers")?.addEventListener("click", () => {
    activateTab("timers");
  });

  $("btn-vent-home")?.addEventListener("click", () => setVentilationMode(true));
  $("btn-vent-away")?.addEventListener("click", () => setVentilationMode(false));

  $("btn-vent-boost")?.addEventListener("click", async () => {
    if (ventActionInFlight) return;
    const boost = getStateRef()?.apartment?.boost;
    const bState = boost?.state || "DISABLED";
    if (bState === "RUNNING") {
      if (!boost?.canExtend || !(boost.extendMinutes && boost.extendMinutes > 0)) {
        return;
      }
      ventActionInFlight = true;
      const added = boost.extendMinutes;
      try {
        const res = await apiPost<{ remainingMinutes?: number }>("/api/apartment/boost/extend", {});
        toast(`Extended Boost +${added}min (${res.remainingMinutes}min left)`);
      } catch (e) {
        toast(errorMessage(e), "err");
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
      const res = await apiPost<{ remainingMinutes?: number }>("/api/apartment/boost", {});
      toast(`Started Boost ${res.remainingMinutes || 25}min on Vallox`);
    } catch (e) {
      toast(errorMessage(e), "err");
    } finally {
      ventActionInFlight = false;
    }
  });

  $("btn-vent-cooling")?.addEventListener("click", async () => {
    if (ventActionInFlight) return;
    const cooling = getStateRef()?.apartment?.cooling;
    const cState = cooling?.state || "DISABLED";
    if (cState === "RUNNING") {
      if (!cooling?.canExtend || !(cooling.extendMinutes && cooling.extendMinutes > 0)) {
        // Not pressable when extend conditions are not met or already at max 59min
        return;
      }
      ventActionInFlight = true;
      const added = cooling.extendMinutes;
      try {
        const res = await apiPost<{ remainingMinutes?: number }>("/api/apartment/cooling/extend", {});
        toast(`Extended Cooling +${added}min (${res.remainingMinutes}min left)`);
      } catch (e) {
        toast(errorMessage(e), "err");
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
      const res = await apiPost<{ remainingMinutes?: number }>("/api/apartment/cooling", {});
      toast(`Started Cooling ${res.remainingMinutes || 25}min on Vallox`);
    } catch (e) {
      toast(errorMessage(e), "err");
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
      const res = await apiPost<{ buttonLabel?: string }>("/api/apartment/fireplace", {});
      toast(`Started ${res.buttonLabel || "Fireplace"} on Vallox`);
    } catch (e) {
      toast(errorMessage(e), "err");
    } finally {
      ventActionInFlight = false;
    }
  });
}

function formatAutoCo2Tooltip(co2Auto: Co2AutoState | null | undefined): string | null {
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

export function formatValloxBanners(
  vallox: ValloxState | null | undefined = {},
  mode: string | undefined = "live",
  valloxOnline = true
) {
  const data: ValloxState = vallox && typeof vallox === "object" ? vallox : {};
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

export function formatVacationBanner(vacationMode: VacationModeState | null | undefined): { show: boolean } {
  const vm: VacationModeState = vacationMode && typeof vacationMode === "object" ? vacationMode : {};
  const show = Boolean(vm.enabled) && (vm.phase === "active" || Boolean(vm.startTriggered));
  return { show };
}

export function formatHeatingFinetuneBanner(heatingFinetune: HeatingFinetuneState | null | undefined) {
  const hf: HeatingFinetuneState = heatingFinetune && typeof heatingFinetune === "object" ? heatingFinetune : {};
  const predMin = hf.predictedEndMin;
  const schedMin = hf.currentScheduledEndMin;
  const show = Boolean(hf.enabled)
    && Boolean(hf.controlMode)
    && !hf.waitingForCycle
    && isFiniteNum(predMin)
    && isFiniteNum(schedMin)
    && predMin > schedMin;
  const predTime = hf.predictedEndTime || "—";
  const schedTime = hf.currentScheduledEndTime || "—";
  return {
    show,
    description: show
      ? `Predicted end (${predTime}) is later than Elutuba's last timer (${schedTime}). Extend the timer so Control mode can finish heating.`
      : "",
    mobileDescription: show
      ? `Predicted ${predTime} > timer ${schedTime}`
      : ""
  };
}

function renderValloxBanners(
  vallox: ValloxState | null | undefined,
  mode: string | undefined,
  valloxOnline: boolean,
  vacationMode: VacationModeState | null | undefined,
  heatingFinetune: HeatingFinetuneState | null | undefined
): void {
  const container = $("home-alert-banners");
  const faultBanner = $("banner-vallox-fault");
  const filterBanner = $("banner-vallox-filter");
  const adjustBanner = $("banner-vallox-adjust");
  const finetuneBanner = $("banner-finetune-timer");
  const vacationBanner = $("banner-vacation-mode");
  if (!container && !faultBanner && !filterBanner && !adjustBanner && !finetuneBanner && !vacationBanner) return;

  const info = formatValloxBanners(vallox, mode, valloxOnline);
  const vacInfo = formatVacationBanner(vacationMode);
  const finetuneInfo = formatHeatingFinetuneBanner(heatingFinetune);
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
  if (finetuneBanner) {
    finetuneBanner.classList.toggle("hidden", !finetuneInfo.show);
    const ftDesc = $("banner-finetune-timer-desc");
    if (ftDesc && finetuneInfo.description) {
      ftDesc.textContent = finetuneInfo.description;
    }
    const ftMobileDesc = $("banner-finetune-timer-desc-mobile");
    if (ftMobileDesc && finetuneInfo.mobileDescription) {
      ftMobileDesc.textContent = finetuneInfo.mobileDescription;
    }
  }
  if (vacationBanner) {
    vacationBanner.classList.toggle("hidden", !vacInfo.show);
  }
  if (container) {
    container.classList.toggle("hidden", !(info.showContainer || vacInfo.show || finetuneInfo.show));
  }
}

export function calcEffectiveVentFanPct(
  vallox: ValloxState | null | undefined,
  apt: ApartmentState | null = null
): number | null {
  if (!vallox || typeof vallox !== "object") {
    return null;
  }
  const hasExtraTimer = isFiniteNum(vallox.extraTimerMinutes);
  const isCooling = (isFiniteNum(vallox.extraTimerMinutes) && vallox.extraTimerMinutes > 0)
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

export function calcVentFanLevel(fanSpeedPct: unknown, valloxOnline = true): number {
  if (!valloxOnline || !isFiniteNum(fanSpeedPct)) {
    return 0;
  }
  if (fanSpeedPct < 40) return 1;
  if (fanSpeedPct <= 55) return 2;
  return 3;
}

export function renderApartment(
  apt: ApartmentState,
  vallox?: ValloxState,
  mode?: string,
  co2?: Co2SensorState
): void {
  if (apt.title) {
    document.title = apt.title;
  }

  const resolvedVallox = vallox !== undefined ? vallox : getStateRef()?.connections?.vallox;
  const resolvedMode = mode !== undefined ? mode : getStateRef()?.mode;
  const resolvedCo2 = co2 !== undefined ? co2 : getStateRef()?.connections?.co2;
  const valloxOnline = isValloxConnected(apt, resolvedVallox);
  renderValloxBanners(resolvedVallox, resolvedMode, valloxOnline, apt.vacationMode, apt.heatingFinetune);

  const fanEl = $("vent-stat-fan");
  if (fanEl) {
    const fanPct = calcEffectiveVentFanPct(resolvedVallox, apt);
    const fanLevel = calcVentFanLevel(fanPct, valloxOnline);
    fanEl.setAttribute("data-level", String(fanLevel));
    const icons = fanEl.children || [];
    for (let i = 0; i < icons.length; i++) {
      icons[i].classList.toggle("is-active", i < fanLevel);
    }
    if (fanLevel > 0 && fanPct !== null) {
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
  const co2Auto = apt.co2Auto || { enabled: false, paused: false };
  const autoEnabled = Boolean(co2Auto.enabled);
  const co2El = $("vent-stat-co2");
  if (co2El) {
    const ppm = resolvedCo2?.co2Ppm;
    const hasCo2 = typeof ppm === "number" && Number.isFinite(ppm);
    co2El.textContent = hasCo2 ? `CO2:${Math.round(ppm)}PPM` : "CO2:—";
    co2El.classList.toggle("is-auto", autoEnabled);
    const tip = formatAutoCo2Tooltip(co2Auto);
    if (tip) {
      co2El.setAttribute("data-tooltip", tip);
    } else {
      co2El.removeAttribute("data-tooltip");
    }
  }

  const cooling: CoolingState = apt.cooling || {
    state: "DISABLED",
    buttonLabel: "Cooling 25min",
    disabledReasons: []
  };
  const boost: BoostState = apt.boost || {
    state: "DISABLED",
    buttonLabel: "Boost 25min",
    disabledReason: "Vallox ventilation data is missing",
    canExtend: false,
    extendMinutes: 0
  };
  const fireplace: FireplaceState = apt.fireplace || {
    state: "DISABLED",
    buttonLabel: "Fireplace",
    disabledReason: "Vallox ventilation data is missing"
  };
  const isCoolingRunning = valloxOnline && cooling.state === "RUNNING";
  const isBoostRunning = valloxOnline && !isCoolingRunning && boost.state === "RUNNING";
  const isFireplaceRunning = valloxOnline && !isCoolingRunning && !isBoostRunning && fireplace.state === "RUNNING";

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
