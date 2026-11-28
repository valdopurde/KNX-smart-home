import { apiPost } from "./api.js";
import { $, setPill, toast } from "./ui.js";

const VALLOX_TEMP_MIN = 5.0;
const VALLOX_TEMP_MAX = 18.0;

let getStateRef = () => null;
let draftTemp = null;
let isDirty = false;
let isSaving = false;

function clampTemp(v) {
  const num = Number(v);
  if (Number.isNaN(num)) return 18.0;
  return Math.min(VALLOX_TEMP_MAX, Math.max(VALLOX_TEMP_MIN, Math.round(num * 2) / 2));
}

function getLiveVallox() {
  return getStateRef()?.connections?.vallox || {};
}

function updateControlsUI() {
  const vallox = getLiveVallox();
  const connected = Boolean(vallox.connected);
  const homeT = typeof vallox.homeTargetTempC === "number" ? vallox.homeTargetTempC : null;
  const awayT = typeof vallox.awayTargetTempC === "number" ? vallox.awayTargetTempC : null;

  const valEl = $("settings-vallox-temp-val");
  const sliderEl = $("settings-vallox-temp-slider");
  const applyBtn = $("btn-settings-vallox-temp-apply");
  const downBtn = $("btn-settings-vallox-temp-down");
  const upBtn = $("btn-settings-vallox-temp-up");
  if (!valEl || !sliderEl || !applyBtn) return;

  const shown = draftTemp != null ? draftTemp : homeT;
  valEl.textContent = shown != null ? shown.toFixed(1) : "—";
  if (shown != null) {
    sliderEl.value = String(shown);
  }

  const differsFromLive = shown != null && (
    homeT == null || awayT == null
    || Math.abs(shown - homeT) > 0.05
    || Math.abs(shown - awayT) > 0.05
  );

  sliderEl.disabled = !connected || isSaving;
  if (downBtn) downBtn.disabled = !connected || isSaving;
  if (upBtn) upBtn.disabled = !connected || isSaving;
  applyBtn.disabled = !connected || isSaving || !differsFromLive;
  applyBtn.textContent = isSaving ? "Saving…" : "Apply";
}

export function renderSettings(vallox = {}) {
  const pill = $("settings-vallox-target-pill");
  const meta = $("settings-vallox-current-meta");
  if (!pill) return;

  const connected = Boolean(vallox.connected);
  const homeT = typeof vallox.homeTargetTempC === "number" ? vallox.homeTargetTempC : null;
  const awayT = typeof vallox.awayTargetTempC === "number" ? vallox.awayTargetTempC : null;

  if (!connected) {
    setPill(pill, "pill-err", "Vallox Offline");
  } else if (homeT != null && awayT != null) {
    if (Math.abs(homeT - awayT) <= 0.05) {
      setPill(pill, "pill-ok", `${homeT.toFixed(1)} °C`);
    } else {
      setPill(pill, "pill-muted", `H ${homeT.toFixed(1)}° / A ${awayT.toFixed(1)}°`);
    }
  } else {
    setPill(pill, "pill-muted", "—");
  }

  if (meta) {
    if (homeT != null && awayT != null) {
      meta.textContent = `Home ${homeT.toFixed(1)}° · Away ${awayT.toFixed(1)}°`;
    } else {
      meta.textContent = "Waiting for Vallox…";
    }
  }

  if (!isDirty && homeT != null) {
    draftTemp = homeT;
  }
  updateControlsUI();
}

export function initSettings(getState) {
  getStateRef = getState;

  const slider = $("settings-vallox-temp-slider");
  const downBtn = $("btn-settings-vallox-temp-down");
  const upBtn = $("btn-settings-vallox-temp-up");
  const applyBtn = $("btn-settings-vallox-temp-apply");
  if (!slider || !applyBtn) return;

  const setDraft = (nextVal) => {
    draftTemp = clampTemp(nextVal);
    isDirty = true;
    updateControlsUI();
  };

  slider.addEventListener("input", () => setDraft(Number(slider.value)));

  downBtn?.addEventListener("click", () => {
    const cur = draftTemp != null ? draftTemp : Number(slider.value || 18);
    setDraft(cur - 1.0);
  });

  upBtn?.addEventListener("click", () => {
    const cur = draftTemp != null ? draftTemp : Number(slider.value || 18);
    setDraft(cur + 1.0);
  });

  applyBtn.addEventListener("click", async () => {
    if (draftTemp == null || isSaving) return;
    isSaving = true;
    updateControlsUI();
    try {
      const res = await apiPost("/api/vallox/target-temp", { value: draftTemp });
      isDirty = false;
      if (typeof res.homeTargetTempC === "number") {
        draftTemp = res.homeTargetTempC;
      }
      toast(`Vallox Home/Away target set to ${Number(res.value ?? draftTemp).toFixed(1)} °C`);
    } catch (e) {
      toast(e.message, "err");
    } finally {
      isSaving = false;
      updateControlsUI();
    }
  });
}
