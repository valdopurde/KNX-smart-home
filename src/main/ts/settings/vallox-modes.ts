import { apiPost } from "../core/api.ts";
import { $, errorMessage, escapeHtml, toast } from "../core/dom.ts";

export interface ModeFieldDef {
  key: ValloxModeFieldKey;
  liveKey?: ValloxNumericSettingKey;
  liveKeys?: readonly ValloxNumericSettingKey[];
  label: string;
  unit: string;
  min: number;
  max: number;
  step: number;
  decimals?: number;
  ticks: string[];
}

export interface ModeDef {
  id: ValloxModeId;
  title: string;
  fields: ModeFieldDef[];
}

export interface ModeDraftState {
  draft: Partial<Record<ValloxModeFieldKey, number>>;
  touchedFields: Set<ValloxModeFieldKey>;
  saving?: boolean;
  graceUntil?: number;
}

export const MODE_DEFS: ModeDef[] = [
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

let storeRef: Store | null = null;
const modeState = new Map<ValloxModeId, ModeDraftState>();

for (const def of MODE_DEFS) {
  modeState.set(def.id, { draft: {}, touchedFields: new Set(), saving: false, graceUntil: 0 });
}

function getLiveVallox(): ValloxState {
  return storeRef?.getState()?.connections?.vallox || {};
}

function clampField(field: ModeFieldDef, val: unknown): number {
  const num = Number(val);
  if (Number.isNaN(num)) return field.min;
  const stepped = field.decimals ? Math.round(num * 2) / 2 : Math.round(num);
  return Math.min(field.max, Math.max(field.min, stepped));
}

function getLiveNumericValues(field: ModeFieldDef, vallox: ValloxState): number[] {
  if (field.liveKeys && field.liveKeys.length > 0) {
    return field.liveKeys.map((k) => vallox[k]).filter((v): v is number => typeof v === "number");
  }
  const v = field.liveKey ? vallox[field.liveKey] : undefined;
  return typeof v === "number" ? [v] : [];
}

function getLiveCanonicalVal(field: ModeFieldDef, vallox: ValloxState): number | undefined {
  const vals = getLiveNumericValues(field, vallox);
  if (!vals.length) return undefined;
  const avg = vals.reduce((a, b) => a + b, 0) / vals.length;
  return field.decimals ? Math.round(avg * 2) / 2 : Math.round(avg);
}

function formatFieldVal(field: ModeFieldDef, val: number | undefined): string {
  if (typeof val !== "number") return "—";
  return field.decimals ? `${val.toFixed(field.decimals)} ${field.unit}` : `${Math.round(val)} ${field.unit}`;
}

function fieldDiffersFromLive(field: ModeFieldDef, draftVal: number | undefined, vallox: ValloxState): boolean {
  if (typeof draftVal !== "number") return false;
  const vals = getLiveNumericValues(field, vallox);
  if (!vals.length) return true;
  return vals.some((lv) =>
    field.decimals ? Math.abs(draftVal - lv) > 0.05 : Math.round(draftVal) !== Math.round(lv)
  );
}

function fieldDiffersFromCanonical(field: ModeFieldDef, draftVal: number | undefined, vallox: ValloxState): boolean {
  const canonical = getLiveCanonicalVal(field, vallox);
  if (typeof draftVal !== "number") return false;
  if (typeof canonical !== "number") return true;
  return field.decimals
    ? Math.abs(draftVal - canonical) > 0.05
    : Math.round(draftVal) !== Math.round(canonical);
}

function buildCards(): void {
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
      const slider = card.querySelector<HTMLInputElement>(`[data-slider="${f.key}"]`);
      slider?.addEventListener("input", () => updateDraftField(def, f, Number(slider.value)));

      card.querySelectorAll<HTMLButtonElement>(`[data-step="${f.key}"]`).forEach((btn) => {
        btn.addEventListener("click", () => {
          const st = modeState.get(def.id)!;
          const vallox = getLiveVallox();
          const liveCanonical = getLiveCanonicalVal(f, vallox);
          const draftVal = st.draft[f.key];
          const cur = typeof draftVal === "number"
            ? draftVal
            : (typeof liveCanonical === "number" ? liveCanonical : f.min);
          updateDraftField(def, f, cur + Number(btn.dataset.delta));
        });
      });
    }

    card.querySelector(`[data-reset="${def.id}"]`)?.addEventListener("click", () => {
      const st = modeState.get(def.id)!;
      const vallox = getLiveVallox();
      st.touchedFields.clear();
      syncDraftFromLive(def, vallox, true);
      updateModeCard(def, vallox);
    });

    card.querySelector(`[data-apply="${def.id}"]`)?.addEventListener("click", () => applyMode(def));

    grid.appendChild(card);
  }
}

function updateDraftField(def: ModeDef, field: ModeFieldDef, rawVal: number): void {
  const st = modeState.get(def.id)!;
  st.draft[field.key] = clampField(field, rawVal);
  st.touchedFields.add(field.key);
  updateModeCard(def, getLiveVallox());
}

function syncDraftFromLive(def: ModeDef, vallox: ValloxState, force = false): void {
  const st = modeState.get(def.id)!;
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

export function fieldShouldApply(
  field: ModeFieldDef,
  draftVal: number | undefined,
  touched: boolean,
  vallox: ValloxState
): boolean {
  return Boolean(touched) && fieldDiffersFromLive(field, draftVal, vallox);
}

export function buildModeSettingsPayload(
  def: ModeDef,
  st: ModeDraftState,
  vallox: ValloxState
): ValloxModeSettingsRequest {
  const payload: ValloxModeSettingsRequest = { mode: def.id };
  for (const f of def.fields) {
    const val = st.draft[f.key];
    if (typeof val === "number" && fieldShouldApply(f, val, st.touchedFields.has(f.key), vallox)) {
      payload[f.key] = val;
    }
  }
  return payload;
}

function modeHasChanges(def: ModeDef, vallox: ValloxState): boolean {
  const st = modeState.get(def.id)!;
  return def.fields.some((f) => fieldShouldApply(f, st.draft[f.key], st.touchedFields.has(f.key), vallox));
}

function modeCanReset(def: ModeDef, vallox: ValloxState): boolean {
  const st = modeState.get(def.id)!;
  return def.fields.some((f) =>
    st.touchedFields.has(f.key)
    && (fieldDiffersFromCanonical(f, st.draft[f.key], vallox)
      || fieldDiffersFromLive(f, st.draft[f.key], vallox))
  );
}

function updateModeCard(def: ModeDef, vallox: ValloxState): void {
  const card = document.querySelector(`.settings-mode-card[data-mode="${def.id}"]`);
  if (!card) return;

  const st = modeState.get(def.id)!;
  const connected = Boolean(vallox.connected);

  for (const f of def.fields) {
    const liveVal = getLiveCanonicalVal(f, vallox);
    const shown = typeof st.draft[f.key] === "number" ? st.draft[f.key] : liveVal;

    const valEl = card.querySelector(`[data-val="${f.key}"]`);
    const slider = card.querySelector<HTMLInputElement>(`[data-slider="${f.key}"]`);

    if (valEl) valEl.textContent = formatFieldVal(f, shown);
    if (slider) {
      if (typeof shown === "number") {
        slider.value = String(shown);
      }
      slider.disabled = !connected || Boolean(st.saving);
    }
    const disabled = !connected || Boolean(st.saving);
    card.querySelectorAll<HTMLButtonElement>(`[data-step="${f.key}"]`).forEach((btn) => {
      btn.disabled = disabled;
    });
  }

  const changed = modeHasChanges(def, vallox);
  const canReset = modeCanReset(def, vallox);
  const applyBtn = card.querySelector<HTMLButtonElement>(`[data-apply="${def.id}"]`);
  const resetBtn = card.querySelector<HTMLButtonElement>(`[data-reset="${def.id}"]`);
  if (applyBtn) {
    applyBtn.disabled = !connected || Boolean(st.saving) || !changed;
    applyBtn.textContent = st.saving ? "Saving…" : "Apply";
  }
  if (resetBtn) {
    resetBtn.disabled = !connected || Boolean(st.saving) || !canReset;
  }
}

async function applyMode(def: ModeDef): Promise<void> {
  const st = modeState.get(def.id)!;
  const vallox = getLiveVallox();
  if (st.saving || !modeHasChanges(def, vallox)) return;

  const payload = buildModeSettingsPayload(def, st, vallox);

  st.saving = true;
  updateModeCard(def, vallox);
  try {
    const res = await apiPost<ValloxModeSettingsResponse>("/api/vallox/mode-settings", payload);
    const { ok: _ok, mode: _mode, ...updatedFields } = res;
    st.touchedFields.clear();
    st.graceUntil = Date.now() + 2000;
    syncDraftFromLive(def, updatedFields, true);
    storeRef?.update((prev) => {
      if (!prev.connections?.vallox) return prev;
      return {
        ...prev,
        connections: {
          ...prev.connections,
          vallox: { ...prev.connections.vallox, ...updatedFields }
        }
      };
    }, ["connVallox", "connections"]);
    toast(`Saved Vallox ${def.title}`);
  } catch (e) {
    toast(errorMessage(e), "err");
  } finally {
    st.saving = false;
    updateModeCard(def, getLiveVallox());
  }
}

export function renderValloxModes(vallox: ValloxState = {}): void {
  buildCards();
  for (const def of MODE_DEFS) {
    syncDraftFromLive(def, vallox, false);
    updateModeCard(def, vallox);
  }
}

export function initValloxModes(store: Store): void {
  storeRef = store;
  buildCards();
}
