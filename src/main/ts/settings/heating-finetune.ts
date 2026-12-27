import { apiPost } from "../core/api.ts";
import { $, escapeHtml, toast } from "../core/dom.ts";

const FINETUNE_TARGET_MIN = 18.0;
const FINETUNE_TARGET_MAX = 22.0;
const FINETUNE_TARGET_DEFAULT = 20.8;
const FINETUNE_EXCLUDE_CONFIRM_MS = 4000;
const FINETUNE_MODE_CONFIRM_MS = 4000;

let storeRef = null;

const finetuneState = {
  draftTarget: FINETUNE_TARGET_DEFAULT,
  touchedTarget: false,
  savingToggle: false,
  savingMode: false,
  savingTarget: false,
  savingExclude: false,
  confirmingExclude: false,
  confirmExcludeTimer: null,
  confirmingMode: null,
  confirmModeTimer: null,
  bound: false,
  graceUntil: 0
};

function clearExcludeConfirmTimer() {
  if (finetuneState.confirmExcludeTimer != null) {
    clearTimeout(finetuneState.confirmExcludeTimer);
    finetuneState.confirmExcludeTimer = null;
  }
}

function resetExcludeConfirm() {
  clearExcludeConfirmTimer();
  finetuneState.confirmingExclude = false;
}

function clearModeConfirmTimer() {
  if (finetuneState.confirmModeTimer != null) {
    clearTimeout(finetuneState.confirmModeTimer);
    finetuneState.confirmModeTimer = null;
  }
}

function resetModeConfirm() {
  clearModeConfirmTimer();
  finetuneState.confirmingMode = null;
}

function getLiveHeatingFinetune() {
  return storeRef?.getState()?.apartment?.heatingFinetune || {};
}

function updateHeatingFinetuneSlice(res) {
  storeRef?.update((prev) => ({
    ...prev,
    apartment: { ...(prev.apartment || {}), heatingFinetune: res }
  }), ["apartment"]);
}

export function clampFinetuneTarget(raw) {
  const num = Number(raw);
  if (Number.isNaN(num)) return FINETUNE_TARGET_DEFAULT;
  const rounded = Math.round(num * 100) / 100;
  return Math.min(FINETUNE_TARGET_MAX, Math.max(FINETUNE_TARGET_MIN, rounded));
}

function syncFinetuneTargetFromLive(live: any = {}, force = false) {
  if (!force && Date.now() < (finetuneState.graceUntil || 0)) {
    return;
  }
  if (!force && finetuneState.touchedTarget) {
    return;
  }
  if (typeof live.targetTempC === "number" && !Number.isNaN(live.targetTempC)) {
    finetuneState.draftTarget = clampFinetuneTarget(live.targetTempC);
  }
}

function finetuneTargetDirty(live: any = {}) {
  const liveTarget = typeof live.targetTempC === "number"
    ? clampFinetuneTarget(live.targetTempC)
    : FINETUNE_TARGET_DEFAULT;
  return finetuneState.touchedTarget && Math.abs(finetuneState.draftTarget - liveTarget) > 0.001;
}

function formatSignedTemp(val, decimals = 1) {
  if (typeof val !== "number" || Number.isNaN(val)) return "—";
  const sign = val > 0 ? "+" : "";
  return `${sign}${val.toFixed(decimals)}°C`;
}

export function classifyFinetuneMae(maeC) {
  if (typeof maeC !== "number" || !Number.isFinite(maeC) || maeC < 0) return "";
  const rounded = Number(maeC.toFixed(2));
  if (rounded <= 0.20) return "is-mae-good";
  if (rounded <= 0.40) return "is-mae-warn";
  return "is-mae-bad";
}

function renderHeatingFinetuneCard(live: any = {}) {
  const toggle = $("toggle-heating-finetune");
  const observeBtn = $("btn-finetune-observe");
  const controlBtn = $("btn-finetune-control");
  const predEl = $("finetune-predicted-time");
  const controlStatusEl = $("finetune-control-status");
  const metaEl = $("finetune-meta");
  const targetValEl = $("finetune-target-val");
  const slider = $("slider-finetune-target");
  const decBtn = $("btn-finetune-target-dec");
  const incBtn = $("btn-finetune-target-inc");
  const excludeBtn = $("btn-finetune-exclude");
  const saveBtn = $("btn-finetune-save");
  const statsEl = $("finetune-stats");
  if (!toggle && !predEl && !slider && !saveBtn) return;

  const enabled = Boolean(live.enabled);
  const controlMode = Boolean(live.controlMode);
  const waiting = enabled && (Boolean(live.waitingForCycle) || !live.predictedEndTime);
  const excluded = Boolean(live.excludeCurrentDay);
  const busy = finetuneState.savingToggle || finetuneState.savingMode
    || finetuneState.savingTarget || finetuneState.savingExclude;

  if (toggle && !finetuneState.savingToggle) {
    toggle.checked = enabled;
    toggle.disabled = busy;
  }

  if (!enabled || finetuneState.confirmingMode === controlMode) {
    resetModeConfirm();
  }

  if (observeBtn) {
    const confirmingObserve = enabled && controlMode && finetuneState.confirmingMode === false;
    observeBtn.classList?.toggle("active-observe", !controlMode);
    observeBtn.classList?.toggle("is-confirming", confirmingObserve);
    observeBtn.disabled = !enabled || busy;
    observeBtn.textContent = confirmingObserve ? "Confirm?" : "Observe";
    observeBtn.setAttribute?.("aria-pressed", String(!controlMode));
  }
  if (controlBtn) {
    const confirmingControl = enabled && !controlMode && finetuneState.confirmingMode === true;
    controlBtn.classList?.toggle("active-control", controlMode);
    controlBtn.classList?.toggle("is-confirming", confirmingControl);
    controlBtn.disabled = !enabled || busy;
    controlBtn.textContent = confirmingControl ? "Confirm?" : "Control";
    controlBtn.setAttribute?.("aria-pressed", String(controlMode));
  }

  if (predEl) {
    if (!enabled) {
      predEl.textContent = "Disabled";
      predEl.classList?.add("is-muted");
    } else if (waiting) {
      predEl.textContent = "Waiting for 05:30 cycle";
      predEl.classList?.add("is-muted");
    } else {
      predEl.textContent = live.predictedEndTime;
      predEl.classList?.remove("is-muted");
    }
  }

  if (controlStatusEl) {
    if (enabled && controlMode && !waiting) {
      if (live.controlCutoffTriggered) {
        const execTime = live.controlCutoffExecutedTime || live.controlCutoffTime || live.predictedEndTime;
        controlStatusEl.textContent = `Elutuba set Away at ${execTime}`;
        controlStatusEl.classList?.remove("hidden");
      } else if (live.controlCutoffTime) {
        controlStatusEl.textContent = `Scheduled: Elutuba → Away at ${live.controlCutoffTime}`;
        controlStatusEl.classList?.remove("hidden");
      } else {
        controlStatusEl.textContent = "";
        controlStatusEl.classList?.add("hidden");
      }
    } else {
      controlStatusEl.textContent = "";
      controlStatusEl.classList?.add("hidden");
    }
  }

  if (metaEl) {
    if (enabled && live.lastError) {
      metaEl.textContent = live.lastError;
      metaEl.classList?.add("is-error");
    } else if (enabled && !waiting) {
      metaEl.classList?.remove("is-error");
      const parts = [];
      if (typeof live.startTempElutubaC === "number") {
        parts.push(`05:30: ${live.startTempElutubaC.toFixed(1)}°C`);
      }
      if (typeof live.calibratedOutTempC === "number") {
        parts.push(`Out: ${formatSignedTemp(live.calibratedOutTempC, 1)}`);
      }
      if (typeof live.forecastSolarSouthKwh === "number") {
        parts.push(`Sun: ${live.forecastSolarSouthKwh.toFixed(1)} kWh/m²`);
      }
      metaEl.textContent = parts.join(" · ");
    } else if (enabled && waiting) {
      metaEl.classList?.remove("is-error");
      metaEl.textContent = "Trains & predicts daily at 05:30 (Tallinn)";
    } else {
      metaEl.classList?.remove("is-error");
      metaEl.textContent = "Enable to learn daily heating curves at 05:30";
    }
  }

  const shownTarget = finetuneState.draftTarget;
  if (targetValEl) {
    targetValEl.textContent = `${shownTarget.toFixed(2)} °C`;
  }
  if (slider) {
    slider.value = String(shownTarget);
    slider.disabled = finetuneState.savingTarget;
  }
  if (decBtn) decBtn.disabled = finetuneState.savingTarget || shownTarget <= FINETUNE_TARGET_MIN;
  if (incBtn) incBtn.disabled = finetuneState.savingTarget || shownTarget >= FINETUNE_TARGET_MAX;

  if (!enabled || excluded) {
    resetExcludeConfirm();
  }

  if (excludeBtn) {
    const confirming = enabled && !excluded && finetuneState.confirmingExclude;
    excludeBtn.disabled = !enabled || busy;
    excludeBtn.textContent = excluded ? "Today excluded" : (confirming ? "Confirm?" : "Exclude today");
    excludeBtn.classList?.toggle("is-excluded", enabled && excluded);
    excludeBtn.classList?.toggle("is-confirming", confirming);
  }

  if (saveBtn) {
    const dirty = finetuneTargetDirty(live);
    saveBtn.disabled = finetuneState.savingTarget || !dirty;
    saveBtn.textContent = finetuneState.savingTarget ? "Saving…" : "Save";
  }

  if (statsEl) {
    const trained = typeof live.trainedDays === "number" ? live.trainedDays : 0;
    const excl = typeof live.excludedDays === "number" ? live.excludedDays : 0;
    const statParts = [escapeHtml(`${trained} ${trained === 1 ? "day" : "days"}`)];
    if (typeof live.maeC === "number" && Number.isFinite(live.maeC) && live.maeC >= 0) {
      const maeCls = classifyFinetuneMae(live.maeC);
      const clsAttr = maeCls ? `finetune-mae ${maeCls}` : "finetune-mae";
      statParts.push(`<span class="${clsAttr}">${escapeHtml(`MAE ±${live.maeC.toFixed(2)}°C`)}</span>`);
    }
    if (excl > 0) {
      statParts.push(escapeHtml(`${excl} excl`));
    }
    statsEl.innerHTML = statParts.join(" · ");
  }
}

function bindHeatingFinetuneCard() {
  if (finetuneState.bound) return;
  const toggle = $("toggle-heating-finetune");
  const observeBtn = $("btn-finetune-observe");
  const controlBtn = $("btn-finetune-control");
  const slider = $("slider-finetune-target");
  const decBtn = $("btn-finetune-target-dec");
  const incBtn = $("btn-finetune-target-inc");
  const excludeBtn = $("btn-finetune-exclude");
  const saveBtn = $("btn-finetune-save");
  if (!toggle && !observeBtn && !controlBtn && !slider && !saveBtn && !excludeBtn) return;
  finetuneState.bound = true;

  const selectControlMode = async (nextControlMode) => {
    const live = getLiveHeatingFinetune();
    if (!live.enabled || finetuneState.savingMode) {
      return;
    }
    if (Boolean(live.controlMode) === nextControlMode) {
      if (finetuneState.confirmingMode !== null) {
        resetModeConfirm();
        renderHeatingFinetuneCard(live);
      }
      return;
    }
    if (finetuneState.confirmingMode !== nextControlMode) {
      finetuneState.confirmingMode = nextControlMode;
      clearModeConfirmTimer();
      finetuneState.confirmModeTimer = setTimeout(() => {
        finetuneState.confirmModeTimer = null;
        if (finetuneState.confirmingMode === nextControlMode) {
          finetuneState.confirmingMode = null;
          renderHeatingFinetuneCard(getLiveHeatingFinetune());
        }
      }, FINETUNE_MODE_CONFIRM_MS);
      finetuneState.confirmModeTimer?.unref?.();
      renderHeatingFinetuneCard(live);
      return;
    }
    resetModeConfirm();
    finetuneState.savingMode = true;
    renderHeatingFinetuneCard(live);
    try {
      const res = await apiPost("/api/apartment/heating-finetune", { controlMode: nextControlMode });
      updateHeatingFinetuneSlice(res);
      toast(nextControlMode ? "Heating Finetune: Control mode" : "Heating Finetune: Observe mode");
    } catch (e) {
      toast(e.message, "err");
    } finally {
      finetuneState.savingMode = false;
      renderHeatingFinetuneCard(getLiveHeatingFinetune());
    }
  };

  if (observeBtn) {
    observeBtn.addEventListener("blur", () => {
      if (finetuneState.confirmingMode === false && !finetuneState.savingMode) {
        resetModeConfirm();
        renderHeatingFinetuneCard(getLiveHeatingFinetune());
      }
    });
    observeBtn.addEventListener("click", () => selectControlMode(false));
  }
  if (controlBtn) {
    controlBtn.addEventListener("blur", () => {
      if (finetuneState.confirmingMode === true && !finetuneState.savingMode) {
        resetModeConfirm();
        renderHeatingFinetuneCard(getLiveHeatingFinetune());
      }
    });
    controlBtn.addEventListener("click", () => selectControlMode(true));
  }

  if (toggle) {
    toggle.addEventListener("change", async () => {
      if (finetuneState.savingToggle) return;
      const nextEnabled = Boolean(toggle.checked);
      finetuneState.savingToggle = true;
      toggle.disabled = true;
      try {
        const res = await apiPost("/api/apartment/heating-finetune", { enabled: nextEnabled });
        updateHeatingFinetuneSlice(res);
        toast(`Heating Finetune ${nextEnabled ? "enabled" : "disabled"}`);
      } catch (e) {
        toggle.checked = !nextEnabled;
        toast(e.message, "err");
      } finally {
        finetuneState.savingToggle = false;
        toggle.disabled = false;
        renderHeatingFinetuneCard(getLiveHeatingFinetune());
      }
    });
  }

  const updateDraftTarget = (raw) => {
    finetuneState.draftTarget = clampFinetuneTarget(raw);
    finetuneState.touchedTarget = true;
    renderHeatingFinetuneCard(getLiveHeatingFinetune());
  };

  if (slider) {
    slider.addEventListener("input", () => updateDraftTarget(Number(slider.value)));
  }
  if (decBtn) {
    decBtn.addEventListener("click", () => updateDraftTarget(finetuneState.draftTarget - 0.01));
  }
  if (incBtn) {
    incBtn.addEventListener("click", () => updateDraftTarget(finetuneState.draftTarget + 0.01));
  }

  if (saveBtn) {
    saveBtn.addEventListener("click", async () => {
      const live = getLiveHeatingFinetune();
      if (finetuneState.savingTarget || !finetuneTargetDirty(live)) return;
      const targetTempC = finetuneState.draftTarget;
      finetuneState.savingTarget = true;
      renderHeatingFinetuneCard(live);
      try {
        const res = await apiPost("/api/apartment/heating-finetune", { targetTempC });
        finetuneState.touchedTarget = false;
        finetuneState.graceUntil = Date.now() + 2000;
        syncFinetuneTargetFromLive(res, true);
        updateHeatingFinetuneSlice(res);
        toast(`Saved Elutuba 23:00 target (${targetTempC.toFixed(2)} °C)`);
      } catch (e) {
        toast(e.message, "err");
      } finally {
        finetuneState.savingTarget = false;
        renderHeatingFinetuneCard(getLiveHeatingFinetune());
      }
    });
  }

  if (excludeBtn) {
    excludeBtn.addEventListener("blur", () => {
      if (finetuneState.confirmingExclude && !finetuneState.savingExclude) {
        resetExcludeConfirm();
        renderHeatingFinetuneCard(getLiveHeatingFinetune());
      }
    });
    excludeBtn.addEventListener("click", async () => {
      const live = getLiveHeatingFinetune();
      if (!live.enabled || finetuneState.savingExclude) return;
      const currentlyExcluded = Boolean(live.excludeCurrentDay);
      if (!currentlyExcluded && !finetuneState.confirmingExclude) {
        finetuneState.confirmingExclude = true;
        clearExcludeConfirmTimer();
        finetuneState.confirmExcludeTimer = setTimeout(() => {
          finetuneState.confirmExcludeTimer = null;
          if (finetuneState.confirmingExclude) {
            finetuneState.confirmingExclude = false;
            renderHeatingFinetuneCard(getLiveHeatingFinetune());
          }
        }, FINETUNE_EXCLUDE_CONFIRM_MS);
        finetuneState.confirmExcludeTimer?.unref?.();
        renderHeatingFinetuneCard(live);
        return;
      }
      resetExcludeConfirm();
      const nextExcluded = !currentlyExcluded;
      finetuneState.savingExclude = true;
      renderHeatingFinetuneCard(live);
      try {
        const res = await apiPost("/api/apartment/heating-finetune", { excludeCurrentDay: nextExcluded });
        updateHeatingFinetuneSlice(res);
        toast(nextExcluded ? "Current day excluded from training" : "Current day included in training");
      } catch (e) {
        toast(e.message, "err");
      } finally {
        finetuneState.savingExclude = false;
        renderHeatingFinetuneCard(getLiveHeatingFinetune());
      }
    });
  }
}

export function renderHeatingFinetune(live = {}) {
  bindHeatingFinetuneCard();
  syncFinetuneTargetFromLive(live, false);
  renderHeatingFinetuneCard(live);
}

export function initHeatingFinetune(store) {
  storeRef = store;
  bindHeatingFinetuneCard();
}
