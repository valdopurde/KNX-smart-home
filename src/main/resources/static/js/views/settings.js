import { apiPost } from "../core/api.js";
import { $, escapeHtml, toast } from "../core/dom.js";
import {
  formatDateTimeInZone,
  formatWallUtcMs,
  instantToWallUtcMs,
  parseWallDateTimeToUtcMs,
  resolveTimeZone,
  zonedDateTimeToEpochMs
} from "../core/time.js";

export const MODE_DEFS = [
  {
    id: "home",
    title: "Home Mode",
    // Registers 20507 (fan) · 20508 (target)
    fields: [
      { key: "fanSpeedPct", liveKey: "homeSpeedPct", label: "Fan Speed (Extract & Supply)", unit: "%", min: 10, max: 100, step: 1, ticks: ["10%", "55%", "100%"] },
      { key: "targetTempC", liveKey: "homeTargetTempC", label: "Target Temperature", unit: "°C", min: 5, max: 18, step: 0.5, decimals: 1, ticks: ["5°", "12°", "18°"] }
    ]
  },
  {
    id: "away",
    title: "Away Mode",
    // Registers 20501 (fan) · 20502 (target)
    fields: [
      { key: "fanSpeedPct", liveKey: "awaySpeedPct", label: "Fan Speed (Extract & Supply)", unit: "%", min: 10, max: 100, step: 1, ticks: ["10%", "55%", "100%"] },
      { key: "targetTempC", liveKey: "awayTargetTempC", label: "Target Temperature", unit: "°C", min: 5, max: 18, step: 0.5, decimals: 1, ticks: ["5°", "12°", "18°"] }
    ]
  },
  {
    id: "boost",
    title: "Boost Mode",
    // Registers 20513 (fan) · 20514 (target)
    fields: [
      { key: "fanSpeedPct", liveKey: "boostSpeedPct", label: "Fan Speed (Extract & Supply)", unit: "%", min: 10, max: 100, step: 1, ticks: ["10%", "55%", "100%"] },
      { key: "targetTempC", liveKey: "boostTargetTempC", label: "Target Temperature", unit: "°C", min: 5, max: 18, step: 0.5, decimals: 1, ticks: ["5°", "12°", "18°"] }
    ]
  },
  {
    id: "cooling",
    title: "Cooling Profile",
    // EXTRA registers 20494 & 20495 (fans) · 20493 (target)
    fields: [
      {
        key: "fanSpeedPct",
        liveKeys: ["extraExtractFanPct", "extraSupplyFanPct"],
        label: "Fan Speed (Extract & Supply)",
        unit: "%",
        min: 10,
        max: 100,
        step: 1,
        ticks: ["10%", "55%", "100%"]
      },
      {
        key: "targetTempC",
        liveKey: "extraTargetTempC",
        label: "Target Temperature",
        unit: "°C",
        min: 5,
        max: 18,
        step: 0.5,
        decimals: 1,
        ticks: ["5°", "12°", "18°"]
      }
    ]
  },
  {
    id: "fireplace",
    title: "Fireplace Mode",
    // Registers 20487 (extract) · 20488 (supply)
    fields: [
      { key: "extractFanPct", liveKey: "fireplaceExtractFanPct", label: "Extract Fan", unit: "%", min: 0, max: 100, step: 1, ticks: ["0%", "50%", "100%"] },
      { key: "supplyFanPct", liveKey: "fireplaceSupplyFanPct", label: "Supply Fan", unit: "%", min: 0, max: 100, step: 1, ticks: ["0%", "50%", "100%"] }
    ]
  }
];

let getStateRef = () => null;
let onAppliedRef = null;
let onCo2AutoChangedRef = null;
let onFireplaceAutoChangedRef = null;
let onVacationModeChangedRef = null;
let onHeatingFinetuneChangedRef = null;
const modeState = new Map();

const FINETUNE_TARGET_MIN = 18.0;
const FINETUNE_TARGET_MAX = 22.0;
const FINETUNE_TARGET_DEFAULT = 20.8;
const FINETUNE_EXCLUDE_CONFIRM_MS = 4000;
const FINETUNE_MODE_CONFIRM_MS = 4000;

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

const vacationState = {
  draftEnabled: false,
  draftStart: "",
  draftEnd: "",
  editingDraft: false,
  saving: false,
  bound: false,
  lastLiveKey: null
};

function createAutoToggleController({ toggleId, endpoint, label, onChanged, renderAfter }) {
  let saving = false;
  let bound = false;

  function bind() {
    if (bound) return;
    const toggle = $(toggleId);
    if (!toggle) return;
    bound = true;
    toggle.addEventListener("change", async () => {
      if (saving) return;
      const nextEnabled = Boolean(toggle.checked);
      saving = true;
      toggle.disabled = true;
      try {
        const res = await apiPost(endpoint, { enabled: nextEnabled });
        onChanged()?.(res);
        toast(`${label} ${nextEnabled ? "enabled" : "disabled"}`);
      } catch (e) {
        toggle.checked = !nextEnabled;
        toast(e.message, "err");
      } finally {
        saving = false;
        toggle.disabled = false;
        renderAfter();
      }
    });
  }

  return {
    bind,
    isSaving: () => saving
  };
}

const co2AutoToggle = createAutoToggleController({
  toggleId: "toggle-co2-auto",
  endpoint: "/api/apartment/co2-auto",
  label: "Automatic CO₂ mode control",
  onChanged: () => onCo2AutoChangedRef,
  renderAfter: () => renderCo2AutoCard(getStateRef()?.apartment?.co2Auto || {})
});

const fireplaceAutoToggle = createAutoToggleController({
  toggleId: "toggle-fireplace-auto",
  endpoint: "/api/apartment/fireplace-auto",
  label: "Automatic Fireplace mode",
  onChanged: () => onFireplaceAutoChangedRef,
  renderAfter: () => renderFireplaceAutoCard(getStateRef()?.apartment?.fireplaceAuto || {})
});

for (const def of MODE_DEFS) {
  modeState.set(def.id, { draft: {}, touchedFields: new Set(), saving: false, graceUntil: 0 });
}

function getLiveVallox() {
  return getStateRef()?.connections?.vallox || {};
}

function clampField(field, val) {
  const num = Number(val);
  if (Number.isNaN(num)) return field.min;
  const stepped = field.decimals ? Math.round(num * 2) / 2 : Math.round(num);
  return Math.min(field.max, Math.max(field.min, stepped));
}

function getLiveNumericValues(field, vallox) {
  if (Array.isArray(field.liveKeys)) {
    return field.liveKeys.map((k) => vallox[k]).filter((v) => typeof v === "number");
  }
  const v = vallox[field.liveKey];
  return typeof v === "number" ? [v] : [];
}

function getLiveCanonicalVal(field, vallox) {
  const vals = getLiveNumericValues(field, vallox);
  if (!vals.length) return undefined;
  const avg = vals.reduce((a, b) => a + b, 0) / vals.length;
  return field.decimals ? Math.round(avg * 2) / 2 : Math.round(avg);
}

function formatFieldVal(field, val) {
  if (typeof val !== "number") return "—";
  return field.decimals ? `${val.toFixed(field.decimals)} ${field.unit}` : `${Math.round(val)} ${field.unit}`;
}

function fieldDiffersFromLive(field, draftVal, vallox) {
  if (typeof draftVal !== "number") return false;
  const vals = getLiveNumericValues(field, vallox);
  if (!vals.length) return true;
  return vals.some((lv) =>
    field.decimals ? Math.abs(draftVal - lv) > 0.05 : Math.round(draftVal) !== Math.round(lv)
  );
}

function fieldDiffersFromCanonical(field, draftVal, vallox) {
  const canonical = getLiveCanonicalVal(field, vallox);
  if (typeof draftVal !== "number") return false;
  if (typeof canonical !== "number") return true;
  return field.decimals
    ? Math.abs(draftVal - canonical) > 0.05
    : Math.round(draftVal) !== Math.round(canonical);
}

function buildCards() {
  const grid = $("settings-modes-grid");
  if (!grid || grid.querySelector?.('.settings-mode-card[data-mode]')) return;

  for (const def of MODE_DEFS) {
    const card = document.createElement("article");
    card.className = "card settings-mode-card";
    card.dataset.mode = def.id;

    const fieldsHtml = def.fields.map((f) => `
      <div class="settings-control-box" data-field-box="${f.key}">
        <div class="settings-control-head">
          <span class="temp-label">${escapeHtml(f.label)}</span>
        </div>
        <div class="settings-control-row">
          <button type="button" class="step-btn step-btn-sm" data-step="${f.key}" data-delta="-${f.step}"
            aria-label="Decrease ${escapeHtml(f.label)}">−</button>
          <div class="settings-control-val" data-val="${f.key}">—</div>
          <button type="button" class="step-btn step-btn-sm" data-step="${f.key}" data-delta="${f.step}"
            aria-label="Increase ${escapeHtml(f.label)}">+</button>
        </div>
        <input class="sp-slider" type="range" min="${f.min}" max="${f.max}" step="${f.step}" value="${f.min}"
          data-slider="${f.key}" aria-label="${escapeHtml(def.title)} ${escapeHtml(f.label)}">
        <div class="slider-ticks">${f.ticks.map((t) => `<span>${escapeHtml(t)}</span>`).join("")}</div>
      </div>
    `).join("");

    card.innerHTML = `
      <div class="card-head card-head-flush">
        <div>
          <div class="card-label">${escapeHtml(def.title)}</div>
        </div>
      </div>
      <div class="settings-field-list">
        ${fieldsHtml}
      </div>
      <div class="settings-actions">
        <div class="settings-actions-btns">
          <button type="button" class="small-btn" data-reset="${def.id}" disabled>Reset</button>
          <button type="button" class="action-btn action-primary-sm" data-apply="${def.id}" disabled>Apply</button>
        </div>
      </div>
    `;

    for (const f of def.fields) {
      const slider = card.querySelector(`[data-slider="${f.key}"]`);
      slider.addEventListener("input", () => updateDraftField(def, f, Number(slider.value)));

      card.querySelectorAll(`[data-step="${f.key}"]`).forEach((btn) => {
        btn.addEventListener("click", () => {
          const st = modeState.get(def.id);
          const vallox = getLiveVallox();
          const liveCanonical = getLiveCanonicalVal(f, vallox);
          const cur = typeof st.draft[f.key] === "number"
            ? st.draft[f.key]
            : (typeof liveCanonical === "number" ? liveCanonical : f.min);
          updateDraftField(def, f, cur + Number(btn.dataset.delta));
        });
      });
    }

    card.querySelector(`[data-reset="${def.id}"]`).addEventListener("click", () => {
      const st = modeState.get(def.id);
      const vallox = getLiveVallox();
      st.touchedFields.clear();
      syncDraftFromLive(def, vallox, true);
      updateModeCard(def, vallox);
    });

    card.querySelector(`[data-apply="${def.id}"]`).addEventListener("click", () => applyMode(def));

    grid.appendChild(card);
  }
}

function updateDraftField(def, field, rawVal) {
  const st = modeState.get(def.id);
  st.draft[field.key] = clampField(field, rawVal);
  st.touchedFields.add(field.key);
  updateModeCard(def, getLiveVallox());
}

function syncDraftFromLive(def, vallox, force = false) {
  const st = modeState.get(def.id);
  if (!force && Date.now() < (st.graceUntil || 0)) {
    return;
  }
  for (const f of def.fields) {
    if (!force && st.touchedFields.has(f.key)) continue;
    const liveVal = getLiveCanonicalVal(f, vallox);
    if (typeof liveVal === "number") {
      st.draft[f.key] = clampField(f, liveVal);
    }
  }
}

export function fieldShouldApply(field, draftVal, touched, vallox) {
  return Boolean(touched) && fieldDiffersFromLive(field, draftVal, vallox);
}

export function buildModeSettingsPayload(def, st, vallox) {
  const payload = { mode: def.id };
  for (const f of def.fields) {
    if (fieldShouldApply(f, st.draft[f.key], st.touchedFields.has(f.key), vallox)) {
      payload[f.key] = st.draft[f.key];
    }
  }
  return payload;
}

function modeHasChanges(def, vallox) {
  const st = modeState.get(def.id);
  return def.fields.some((f) => fieldShouldApply(f, st.draft[f.key], st.touchedFields.has(f.key), vallox));
}

function modeCanReset(def, vallox) {
  const st = modeState.get(def.id);
  return def.fields.some((f) =>
    st.touchedFields.has(f.key)
    && (fieldDiffersFromCanonical(f, st.draft[f.key], vallox)
      || fieldDiffersFromLive(f, st.draft[f.key], vallox))
  );
}

function updateModeCard(def, vallox) {
  const card = document.querySelector(`.settings-mode-card[data-mode="${def.id}"]`);
  if (!card) return;

  const st = modeState.get(def.id);
  const connected = Boolean(vallox.connected);

  for (const f of def.fields) {
    const liveVal = getLiveCanonicalVal(f, vallox);
    const shown = typeof st.draft[f.key] === "number" ? st.draft[f.key] : liveVal;

    const valEl = card.querySelector(`[data-val="${f.key}"]`);
    const slider = card.querySelector(`[data-slider="${f.key}"]`);

    valEl.textContent = formatFieldVal(f, shown);
    if (typeof shown === "number") {
      slider.value = String(shown);
    }
    const disabled = !connected || st.saving;
    slider.disabled = disabled;
    card.querySelectorAll(`[data-step="${f.key}"]`).forEach((btn) => {
      btn.disabled = disabled;
    });
  }

  const changed = modeHasChanges(def, vallox);
  const canReset = modeCanReset(def, vallox);
  const applyBtn = card.querySelector(`[data-apply="${def.id}"]`);
  const resetBtn = card.querySelector(`[data-reset="${def.id}"]`);
  applyBtn.disabled = !connected || st.saving || !changed;
  applyBtn.textContent = st.saving ? "Saving…" : "Apply";
  resetBtn.disabled = !connected || st.saving || !canReset;
}

async function applyMode(def) {
  const st = modeState.get(def.id);
  const vallox = getLiveVallox();
  if (st.saving || !modeHasChanges(def, vallox)) return;

  const payload = buildModeSettingsPayload(def, st, vallox);

  st.saving = true;
  updateModeCard(def, vallox);
  try {
    const res = await apiPost("/api/vallox/mode-settings", payload);
    st.touchedFields.clear();
    st.graceUntil = Date.now() + 2000;
    syncDraftFromLive(def, res, true);
    onAppliedRef?.(res);
    toast(`Saved Vallox ${def.title}`);
  } catch (e) {
    toast(e.message, "err");
  } finally {
    st.saving = false;
    updateModeCard(def, getLiveVallox());
  }
}

function renderCo2AutoCard(co2Auto = {}) {
  const enabled = Boolean(co2Auto.enabled);
  const paused = enabled && Boolean(co2Auto.paused);
  const toggle = $("toggle-co2-auto");
  if (toggle && !co2AutoToggle.isSaving()) {
    toggle.checked = enabled;
    toggle.disabled = false;
  }
  const sw = $("switch-co2-auto");
  if (sw) {
    sw.classList?.toggle("is-paused", paused);
    if (paused) {
      sw.setAttribute?.("title", co2Auto.pillLabel || "Auto (Paused)");
    } else {
      sw.removeAttribute?.("title");
    }
  }
}

function renderFireplaceAutoCard(fireplaceAuto = {}) {
  const enabled = fireplaceAuto.enabled !== false;
  const toggle = $("toggle-fireplace-auto");
  if (toggle && !fireplaceAutoToggle.isSaving()) {
    toggle.checked = enabled;
    toggle.disabled = false;
  }
}

export function clampFinetuneTarget(raw) {
  const num = Number(raw);
  if (Number.isNaN(num)) return FINETUNE_TARGET_DEFAULT;
  const rounded = Math.round(num * 100) / 100;
  return Math.min(FINETUNE_TARGET_MAX, Math.max(FINETUNE_TARGET_MIN, rounded));
}

function getLiveHeatingFinetune() {
  return getStateRef()?.apartment?.heatingFinetune || {};
}

function syncFinetuneTargetFromLive(live = {}, force = false) {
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

function finetuneTargetDirty(live = {}) {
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

function renderHeatingFinetuneCard(live = {}) {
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
      onHeatingFinetuneChangedRef?.(res);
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
        onHeatingFinetuneChangedRef?.(res);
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
        onHeatingFinetuneChangedRef?.(res);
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
        onHeatingFinetuneChangedRef?.(res);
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

function resolveSettingsTimeZone(explicitTz) {
  return resolveTimeZone(explicitTz !== undefined ? explicitTz : getStateRef()?.server?.timeZone);
}

export function parseLocalDateTimeInput(raw, timeZone) {
  return zonedDateTimeToEpochMs(raw, resolveSettingsTimeZone(timeZone));
}

const VACATION_REFRESH_START_OFFSET_MIN = 5;
const VACATION_REFRESH_END_DURATION_MIN = 60;

export function refreshPastVacationDraftDates({ draftStart = "", draftEnd = "", now = new Date(), timeZone } = {}) {
  const tz = resolveTimeZone(timeZone);
  const nowDate = now instanceof Date ? now : new Date(now);
  const nowMs = nowDate.getTime();
  const nowWallMs = instantToWallUtcMs(nowMs, tz);
  let nextStart = draftStart || "";
  let nextEnd = draftEnd || "";

  let startWallMs = parseWallDateTimeToUtcMs(nextStart);
  let startUpdated = false;
  if (nextStart && (Number.isNaN(startWallMs) || startWallMs <= nowWallMs)) {
    nextStart = formatDateTimeInZone(nowMs + VACATION_REFRESH_START_OFFSET_MIN * 60_000, tz);
    startWallMs = parseWallDateTimeToUtcMs(nextStart);
    startUpdated = true;
  }

  const endWallMs = parseWallDateTimeToUtcMs(nextEnd);
  const endIsPast = Boolean(nextEnd) && (Number.isNaN(endWallMs) || endWallMs <= nowWallMs);
  const endNotAfterBumpedStart = startUpdated && Boolean(nextEnd) && !Number.isNaN(startWallMs) && endWallMs <= startWallMs;
  if (endIsPast || endNotAfterBumpedStart) {
    if (startUpdated || Number.isNaN(startWallMs)) {
      nextEnd = formatDateTimeInZone(
        nowMs + (VACATION_REFRESH_START_OFFSET_MIN + VACATION_REFRESH_END_DURATION_MIN) * 60_000,
        tz
      );
    } else {
      nextEnd = formatWallUtcMs(startWallMs + VACATION_REFRESH_END_DURATION_MIN * 60_000);
    }
  }

  return { draftStart: nextStart, draftEnd: nextEnd };
}

export function formatVacationDuration(startAt, endAt) {
  const startWallMs = parseWallDateTimeToUtcMs(startAt);
  const endWallMs = parseWallDateTimeToUtcMs(endAt);
  if (Number.isNaN(startWallMs) || Number.isNaN(endWallMs) || endWallMs <= startWallMs) {
    return "";
  }
  const totalMinutes = Math.round((endWallMs - startWallMs) / 60_000);
  if (totalMinutes <= 0) return "";

  const days = Math.floor(totalMinutes / 1440);
  const hours = Math.floor((totalMinutes % 1440) / 60);
  const minutes = totalMinutes % 60;

  const parts = [];
  if (days > 0) parts.push(`${days} ${days === 1 ? "day" : "days"}`);
  if (hours > 0) parts.push(`${hours} ${hours === 1 ? "hour" : "hours"}`);
  if (minutes > 0) parts.push(`${minutes} ${minutes === 1 ? "minute" : "minutes"}`);
  return parts.join(" ");
}

export function validateVacationDraft({ draftEnabled, draftStart, draftEnd, live = {}, now = new Date(), timeZone }) {
  const tz = resolveTimeZone(timeZone);
  const nowWallMs = instantToWallUtcMs(now, tz);
  const liveEnabled = Boolean(live.enabled);
  const liveActive = liveEnabled && (live.phase === "active" || Boolean(live.startTriggered));
  const liveStart = live.startAt || "";
  const liveEnd = live.endAt || "";

  if (!draftEnabled) {
    return {
      valid: false,
      dirty: false,
      canSave: false,
      isError: false,
      hint: ""
    };
  }

  if (liveActive) {
    const dirty = draftEnd !== liveEnd;
    if (!dirty) {
      const duration = formatVacationDuration(liveStart, liveEnd);
      return {
        valid: true,
        dirty: false,
        canSave: false,
        isError: false,
        hint: duration
          ? `Active ${duration} · Adjust end date/time and click Save to update.`
          : "Active · Adjust end date/time and click Save to update."
      };
    }
    const endWallMs = parseWallDateTimeToUtcMs(draftEnd);
    const startWallMs = parseWallDateTimeToUtcMs(liveStart);
    if (!draftEnd || Number.isNaN(endWallMs)) {
      return {
        valid: false,
        dirty: true,
        canSave: false,
        isError: true,
        hint: "Select a valid end date/time."
      };
    }
    if (endWallMs <= nowWallMs) {
      return {
        valid: false,
        dirty: true,
        canSave: false,
        isError: true,
        hint: "End date/time must be in the future."
      };
    }
    if (!Number.isNaN(startWallMs) && endWallMs <= startWallMs) {
      return {
        valid: false,
        dirty: true,
        canSave: false,
        isError: true,
        hint: "End date/time must be after start date/time."
      };
    }
    return {
      valid: true,
      dirty: true,
      canSave: true,
      isError: false,
      hint: "Click Save to update end date/time."
    };
  }

  const dirty = !liveEnabled || draftStart !== liveStart || draftEnd !== liveEnd;
  if (!dirty) {
    const duration = formatVacationDuration(liveStart, liveEnd);
    return {
      valid: true,
      dirty: false,
      canSave: false,
      isError: false,
      hint: duration
        ? `Scheduled ${duration} · Edit dates and click Save to update.`
        : "Scheduled · Edit dates and click Save to update."
    };
  }
  if (!draftStart || !draftEnd) {
    return {
      valid: false,
      dirty: true,
      canSave: false,
      isError: false,
      hint: "Select both start and end date/time, then click Save."
    };
  }
  const startWallMs = parseWallDateTimeToUtcMs(draftStart);
  const endWallMs = parseWallDateTimeToUtcMs(draftEnd);
  if (Number.isNaN(startWallMs) || Number.isNaN(endWallMs)) {
    return {
      valid: false,
      dirty: true,
      canSave: false,
      isError: true,
      hint: "Enter valid start and end dates."
    };
  }
  if (startWallMs <= nowWallMs) {
    return {
      valid: false,
      dirty: true,
      canSave: false,
      isError: true,
      hint: "Start date/time must be in the future."
    };
  }
  if (endWallMs <= startWallMs) {
    return {
      valid: false,
      dirty: true,
      canSave: false,
      isError: true,
      hint: "End date/time must be after start date/time."
    };
  }
  return {
    valid: true,
    dirty: true,
    canSave: true,
    isError: false,
    hint: liveEnabled ? "Click Save to update vacation schedule." : "Click Save to activate Vacation Mode."
  };
}

function getLiveVacationMode() {
  return getStateRef()?.apartment?.vacationMode || {};
}

function vacationLiveKey(vm = {}) {
  return `${Boolean(vm.enabled)}|${vm.startAt || ""}|${vm.endAt || ""}|${vm.phase || "off"}`;
}

function syncVacationFromLive(live = {}, force = false) {
  const key = vacationLiveKey(live);
  const liveChanged = vacationState.lastLiveKey !== key;
  vacationState.lastLiveKey = key;

  if (vacationState.saving && !force) {
    return;
  }
  if (!force && vacationState.editingDraft && !liveChanged) {
    return;
  }
  if (!force && vacationState.editingDraft && liveChanged && live.enabled && (live.phase === "active" || live.startTriggered)) {
    vacationState.draftEnabled = true;
    vacationState.draftStart = live.startAt || "";
    return;
  }

  vacationState.draftEnabled = Boolean(live.enabled);
  vacationState.draftStart = live.startAt || "";
  vacationState.draftEnd = live.endAt || "";
  vacationState.editingDraft = false;
}

function formatVacationDisplayTime(raw) {
  return typeof raw === "string" && raw.trim() ? raw.trim().replace("T", " ") : "";
}

function renderVacationModeCard(live = {}, { syncInputs = true } = {}) {
  const toggle = $("toggle-vacation-mode");
  const startInput = $("input-vacation-start");
  const endInput = $("input-vacation-end");
  const saveBtn = $("btn-vacation-save");
  const statusSub = $("vacation-status-sub");
  const hintEl = $("vacation-hint");
  if (!toggle && !startInput && !endInput && !saveBtn) return;

  const liveEnabled = Boolean(live.enabled);
  const liveActive = liveEnabled && (live.phase === "active" || Boolean(live.startTriggered));
  const now = new Date();
  const tz = resolveSettingsTimeZone();
  const minVal = formatDateTimeInZone(now, tz);
  const check = validateVacationDraft({
    draftEnabled: vacationState.draftEnabled,
    draftStart: vacationState.draftStart,
    draftEnd: vacationState.draftEnd,
    live,
    now,
    timeZone: tz
  });

  if (toggle) {
    toggle.checked = vacationState.draftEnabled;
    toggle.disabled = vacationState.saving;
  }
  const activeEl = typeof document !== "undefined" ? document.activeElement : null;
  if (startInput) {
    if (syncInputs && activeEl !== startInput && startInput.value !== vacationState.draftStart) {
      startInput.value = vacationState.draftStart;
    }
    if (syncInputs && activeEl !== startInput && startInput.min !== minVal) {
      startInput.min = minVal;
    }
    startInput.disabled = vacationState.saving || !vacationState.draftEnabled || liveActive;
  }
  if (endInput) {
    if (syncInputs && activeEl !== endInput && endInput.value !== vacationState.draftEnd) {
      endInput.value = vacationState.draftEnd;
    }
    if (syncInputs && activeEl !== endInput && endInput.min !== minVal) {
      endInput.min = minVal;
    }
    endInput.disabled = vacationState.saving || !vacationState.draftEnabled;
  }
  if (saveBtn) {
    saveBtn.disabled = vacationState.saving || !vacationState.draftEnabled || !check.canSave;
    saveBtn.textContent = vacationState.saving ? "Saving…" : "Save";
  }
  if (statusSub) {
    if (liveActive) {
      statusSub.textContent = `Active · Ends ${formatVacationDisplayTime(live.endAt)}`;
    } else if (liveEnabled && live.startAt && live.endAt) {
      statusSub.textContent = `Scheduled · ${formatVacationDisplayTime(live.startAt)} → ${formatVacationDisplayTime(live.endAt)}`;
    } else {
      statusSub.textContent = "Sets all rooms to Away, enables Auto CO₂, and pauses Heating Finetune; sets Vannituba & Elutuba to Home on end";
    }
  }
  if (hintEl) {
    hintEl.textContent = check.hint;
    hintEl.classList?.toggle("vacation-hint-err", Boolean(check.isError));
  }
}

function bindVacationModeCard() {
  if (vacationState.bound) return;
  const toggle = $("toggle-vacation-mode");
  const startInput = $("input-vacation-start");
  const endInput = $("input-vacation-end");
  const saveBtn = $("btn-vacation-save");
  if (!toggle || !startInput || !endInput || !saveBtn) return;
  vacationState.bound = true;

  toggle.addEventListener("change", async () => {
    if (vacationState.saving) return;
    const live = getLiveVacationMode();
    const nextChecked = Boolean(toggle.checked);

    if (nextChecked) {
      vacationState.draftEnabled = true;
      vacationState.editingDraft = true;
      if (!live.enabled) {
        const refreshed = refreshPastVacationDraftDates({
          draftStart: vacationState.draftStart,
          draftEnd: vacationState.draftEnd,
          timeZone: resolveSettingsTimeZone()
        });
        vacationState.draftStart = refreshed.draftStart;
        vacationState.draftEnd = refreshed.draftEnd;
      }
      renderVacationModeCard(live);
      return;
    }

    if (!live.enabled) {
      vacationState.draftEnabled = false;
      vacationState.draftStart = live.startAt || "";
      vacationState.draftEnd = live.endAt || "";
      vacationState.editingDraft = false;
      renderVacationModeCard(live);
      return;
    }

    const wasActive = live.phase === "active" || Boolean(live.startTriggered);
    vacationState.draftEnabled = false;
    vacationState.saving = true;
    renderVacationModeCard(live);
    try {
      const res = await apiPost("/api/apartment/vacation-mode", { enabled: false });
      syncVacationFromLive(res, true);
      onVacationModeChangedRef?.(res);
      toast(wasActive ? "Vacation Mode disabled · Vannituba & Elutuba set to Home" : "Vacation Mode disabled");
    } catch (e) {
      vacationState.draftEnabled = true;
      toggle.checked = true;
      toast(e.message, "err");
    } finally {
      vacationState.saving = false;
      renderVacationModeCard(getLiveVacationMode());
    }
  });

  const onDateChanged = () => {
    vacationState.draftStart = startInput.value || "";
    vacationState.draftEnd = endInput.value || "";
    vacationState.editingDraft = true;
    renderVacationModeCard(getLiveVacationMode(), { syncInputs: false });
  };
  startInput.addEventListener("input", onDateChanged);
  startInput.addEventListener("change", onDateChanged);
  endInput.addEventListener("input", onDateChanged);
  endInput.addEventListener("change", onDateChanged);

  saveBtn.addEventListener("click", async () => {
    if (vacationState.saving) return;
    const live = getLiveVacationMode();
    const check = validateVacationDraft({
      draftEnabled: vacationState.draftEnabled,
      draftStart: vacationState.draftStart,
      draftEnd: vacationState.draftEnd,
      live,
      timeZone: resolveSettingsTimeZone()
    });
    if (!check.canSave) {
      if (check.hint) toast(check.hint, "err");
      renderVacationModeCard(live);
      return;
    }

    const payload = {
      enabled: true,
      startAt: (live.enabled && (live.phase === "active" || live.startTriggered))
        ? live.startAt
        : vacationState.draftStart,
      endAt: vacationState.draftEnd
    };

    vacationState.saving = true;
    renderVacationModeCard(live);
    try {
      const res = await apiPost("/api/apartment/vacation-mode", payload);
      syncVacationFromLive(res, true);
      onVacationModeChangedRef?.(res);
      toast("Saved Vacation Mode");
    } catch (e) {
      toast(e.message, "err");
    } finally {
      vacationState.saving = false;
      renderVacationModeCard(getLiveVacationMode());
    }
  });
}

export function renderSettings(
  vallox = {},
  co2Auto = {},
  fireplaceAuto = {},
  vacationMode = {},
  heatingFinetune = {}
) {
  buildCards();
  co2AutoToggle.bind();
  fireplaceAutoToggle.bind();
  bindHeatingFinetuneCard();
  bindVacationModeCard();
  renderCo2AutoCard(co2Auto);
  renderFireplaceAutoCard(fireplaceAuto);
  syncFinetuneTargetFromLive(heatingFinetune, false);
  renderHeatingFinetuneCard(heatingFinetune);
  syncVacationFromLive(vacationMode, false);
  renderVacationModeCard(vacationMode);
  for (const def of MODE_DEFS) {
    syncDraftFromLive(def, vallox, false);
    updateModeCard(def, vallox);
  }
}

export function initSettings(
  getState,
  onApplied = null,
  onCo2AutoChanged = null,
  onFireplaceAutoChanged = null,
  onVacationModeChanged = null,
  onHeatingFinetuneChanged = null
) {
  getStateRef = getState;
  onAppliedRef = onApplied;
  onCo2AutoChangedRef = onCo2AutoChanged;
  onFireplaceAutoChangedRef = onFireplaceAutoChanged;
  onVacationModeChangedRef = onVacationModeChanged;
  onHeatingFinetuneChangedRef = onHeatingFinetuneChanged;
  buildCards();
  co2AutoToggle.bind();
  fireplaceAutoToggle.bind();
  bindHeatingFinetuneCard();
  bindVacationModeCard();
}
