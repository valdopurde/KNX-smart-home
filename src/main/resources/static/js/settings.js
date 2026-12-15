import { apiPost } from "./api.js";
import { $, escapeHtml, setPill, toast } from "./ui.js";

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
let co2AutoSaving = false;
let co2AutoBound = false;
let fireplaceAutoSaving = false;
let fireplaceAutoBound = false;
const modeState = new Map();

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

function formatLiveFieldVal(field, vallox) {
  const vals = getLiveNumericValues(field, vallox);
  if (!vals.length) return "—";
  if (vals.length === 2 && Math.round(vals[0]) !== Math.round(vals[1])) {
    return `Ext ${Math.round(vals[0])}% / Sup ${Math.round(vals[1])}%`;
  }
  return formatFieldVal(field, vals[0]);
}

function formatPillFieldVal(field, vallox) {
  const vals = getLiveNumericValues(field, vallox);
  if (!vals.length) return null;
  if (vals.length === 2 && Math.round(vals[0]) !== Math.round(vals[1])) {
    return `${Math.round(vals[0])}/${Math.round(vals[1])}%`;
  }
  return field.decimals ? `${vals[0].toFixed(1)}°` : `${Math.round(vals[0])}%`;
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
  if (!grid || grid.children.length > 0) return;

  for (const def of MODE_DEFS) {
    const card = document.createElement("article");
    card.className = "card settings-mode-card";
    card.dataset.mode = def.id;

    const fieldsHtml = def.fields.map((f) => `
      <div class="settings-control-box" data-field-box="${f.key}">
        <div class="settings-control-head">
          <span class="temp-label">${escapeHtml(f.label)}</span>
          <span class="mono" style="font-size:0.74rem;color:var(--text-muted)" data-live="${f.key}">Live: —</span>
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

    const noteHtml = def.note
      ? `<div class="settings-note-box">${escapeHtml(def.note)}</div>`
      : "";

    const subtitleHtml = def.subtitle
      ? `<div class="card-sub">${escapeHtml(def.subtitle)}</div>`
      : "";

    card.innerHTML = `
      <div class="card-head" style="margin-bottom:0">
        <div>
          <div class="card-label">${escapeHtml(def.title)}</div>
          ${subtitleHtml}
        </div>
        <span class="pill pill-muted" data-pill="${def.id}">—</span>
      </div>
      <div class="settings-field-list">
        ${fieldsHtml}
        ${noteHtml}
      </div>
      <div class="settings-actions">
        <span class="card-sub">Writes only changed registers.</span>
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
  const pill = card.querySelector(`[data-pill="${def.id}"]`);

  if (!connected) {
    setPill(pill, "pill-err", "Offline");
  } else {
    const summaryParts = def.fields
      .map((f) => formatPillFieldVal(f, vallox))
      .filter(Boolean);
    setPill(pill, summaryParts.length ? "pill-ok" : "pill-muted",
      summaryParts.length ? summaryParts.join(" · ") : "—");
  }

  for (const f of def.fields) {
    const liveVal = getLiveCanonicalVal(f, vallox);
    const shown = typeof st.draft[f.key] === "number" ? st.draft[f.key] : liveVal;

    const liveEl = card.querySelector(`[data-live="${f.key}"]`);
    const valEl = card.querySelector(`[data-val="${f.key}"]`);
    const slider = card.querySelector(`[data-slider="${f.key}"]`);

    liveEl.textContent = `Live: ${formatLiveFieldVal(f, vallox)}`;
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

function bindCo2AutoToggle() {
  if (co2AutoBound) return;
  const toggle = $("toggle-co2-auto");
  if (!toggle) return;
  co2AutoBound = true;
  toggle.addEventListener("change", async () => {
    if (co2AutoSaving) return;
    const nextEnabled = Boolean(toggle.checked);
    co2AutoSaving = true;
    toggle.disabled = true;
    try {
      const res = await apiPost("/api/apartment/co2-auto", { enabled: nextEnabled });
      onCo2AutoChangedRef?.(res);
      toast(`Automatic CO₂ mode control ${nextEnabled ? "enabled" : "disabled"}`);
    } catch (e) {
      toggle.checked = !nextEnabled;
      toast(e.message, "err");
    } finally {
      co2AutoSaving = false;
      toggle.disabled = false;
      renderCo2AutoCard(getStateRef()?.apartment?.co2Auto || {});
    }
  });
}

function renderCo2AutoCard(co2Auto = {}) {
  const enabled = Boolean(co2Auto.enabled);
  const paused = enabled && Boolean(co2Auto.paused);
  const toggle = $("toggle-co2-auto");
  if (toggle && !co2AutoSaving) {
    toggle.checked = enabled;
    toggle.disabled = false;
  }
  const pill = $("settings-co2-auto-pill");
  if (pill) {
    if (!enabled) {
      setPill(pill, "pill-muted", "Off");
    } else if (paused) {
      setPill(pill, "pill-auto pill-auto-paused", co2Auto.pillLabel || "Auto (Paused)");
    } else {
      setPill(pill, "pill-auto", co2Auto.pillLabel || "Auto");
    }
  }
}

function bindFireplaceAutoToggle() {
  if (fireplaceAutoBound) return;
  const toggle = $("toggle-fireplace-auto");
  if (!toggle) return;
  fireplaceAutoBound = true;
  toggle.addEventListener("change", async () => {
    if (fireplaceAutoSaving) return;
    const nextEnabled = Boolean(toggle.checked);
    fireplaceAutoSaving = true;
    toggle.disabled = true;
    try {
      const res = await apiPost("/api/apartment/fireplace-auto", { enabled: nextEnabled });
      onFireplaceAutoChangedRef?.(res);
      toast(`Automatic Fireplace mode ${nextEnabled ? "enabled" : "disabled"}`);
    } catch (e) {
      toggle.checked = !nextEnabled;
      toast(e.message, "err");
    } finally {
      fireplaceAutoSaving = false;
      toggle.disabled = false;
      renderFireplaceAutoCard(getStateRef()?.apartment?.fireplaceAuto || {});
    }
  });
}

function renderFireplaceAutoCard(fireplaceAuto = {}) {
  const enabled = fireplaceAuto.enabled !== false;
  const toggle = $("toggle-fireplace-auto");
  if (toggle && !fireplaceAutoSaving) {
    toggle.checked = enabled;
    toggle.disabled = false;
  }
  const pill = $("settings-fireplace-auto-pill");
  if (pill) {
    setPill(pill, enabled ? "pill-fireplace" : "pill-muted", enabled ? "On" : "Off");
  }
}

export function renderSettings(vallox = {}, co2Auto = {}, fireplaceAuto = {}) {
  buildCards();
  bindCo2AutoToggle();
  bindFireplaceAutoToggle();
  renderCo2AutoCard(co2Auto);
  renderFireplaceAutoCard(fireplaceAuto);
  for (const def of MODE_DEFS) {
    syncDraftFromLive(def, vallox, false);
    updateModeCard(def, vallox);
  }
}

export function initSettings(
  getState,
  onApplied = null,
  onCo2AutoChanged = null,
  onFireplaceAutoChanged = null
) {
  getStateRef = getState;
  onAppliedRef = onApplied;
  onCo2AutoChangedRef = onCo2AutoChanged;
  onFireplaceAutoChangedRef = onFireplaceAutoChanged;
  buildCards();
  bindCo2AutoToggle();
  bindFireplaceAutoToggle();
}
