import { apiDelete, apiPost, apiPut } from "../core/api.ts";
import { $, ALL_DAYS, errorMessage, escapeHtml, TEMP_MAX, TEMP_MIN, toast } from "../core/dom.ts";
import {
  COOLING_DEFAULT_MINUTES,
  COOLING_DP_KEY,
  COOLING_MAX_MINUTES,
  COOLING_MIN_MINUTES,
  TIMER_KINDS,
  VALLOX_TEMP_DEFAULT,
  VALLOX_TEMP_DP_KEY,
  VALLOX_TEMP_MAX,
  VALLOX_TEMP_MAX_TIMERS,
  VALLOX_TEMP_MIN
} from "./timer-kinds.ts";

const DEFAULT_TIMER_TARGETS: TimerTarget[] = [
  { roomId: "vannituba", name: "Vannituba", englishName: "Bathroom", datapoints: [{ dpId: 5, ga: "5/1/7", label: "Temperature Setpoint", dpt: "9.001" }] },
  { roomId: "elutuba", name: "Elutuba", englishName: "Living Room", datapoints: [{ dpId: 8, ga: "5/2/2", label: "Temperature Setpoint", dpt: "9.001" }] },
  { roomId: "magamistuba", name: "Magamistuba", englishName: "Bedroom", datapoints: [{ dpId: 11, ga: "5/3/2", label: "Temperature Setpoint", dpt: "9.001" }] },
  {
    roomId: "apartment",
    name: "Korter",
    englishName: "Apartment",
    datapoints: [
      { dpId: 1, ga: "5/0/2", label: "All Rooms (Away / Home)", dpt: "1.xxx", trueLabel: "Home", falseLabel: "Away" },
      { dpId: 19, ga: "5/0/3", label: "Ventilatsioon (Away / Home)", dpt: "1.xxx", trueLabel: "Home", falseLabel: "Away" }
    ]
  }
];

const COOLING_DATAPOINT: TimerDatapoint = {
  kind: "cooling",
  dpId: COOLING_DP_KEY,
  label: "Cooling",
  dpt: "cooling-min",
  minMinutes: COOLING_MIN_MINUTES,
  maxMinutes: COOLING_MAX_MINUTES
};

const VALLOX_TEMP_DATAPOINT: TimerDatapoint = {
  kind: "valloxTemp",
  dpId: VALLOX_TEMP_DP_KEY,
  label: "Vallox Target Temp (Home / Away)",
  dpt: "vallox-temp",
  minTemp: VALLOX_TEMP_MIN,
  maxTemp: VALLOX_TEMP_MAX
};

let getStateRef: () => AppState | null = () => null;
let pendingDeleteTimer: WeeklyTimer | null = null;
let editingTimerId: number | string | null = null;
let editingTimerKind: TimerKind | null = null;
let addTimerRoomId = "vannituba";
let addTimerBoolValue = true;
let activeModalToken = 0;
let activeDeleteModalToken = 0;

function getDatapointKey(dp: TimerDatapoint | null | undefined): string {
  if (!dp) return "";
  if (dp.kind === "cooling") return COOLING_DP_KEY;
  if (dp.kind === "valloxTemp") return VALLOX_TEMP_DP_KEY;
  return String(dp.dpId ?? "");
}

function getTimerTargets(): TimerTarget[] {
  const state = getStateRef();
  const base = (state && Array.isArray(state.timerTargets) && state.timerTargets.length)
    ? state.timerTargets
    : DEFAULT_TIMER_TARGETS;
  return base.map((t) => {
    if (t.roomId !== "apartment") return t;
    const dps = Array.isArray(t.datapoints) ? [...t.datapoints] : [];
    if (!dps.some((d) => d.kind === "cooling")) dps.push(COOLING_DATAPOINT);
    if (!dps.some((d) => d.kind === "valloxTemp")) dps.push(VALLOX_TEMP_DATAPOINT);
    return { ...t, datapoints: dps };
  });
}

function getAvailableDatapoints(target: TimerTarget | undefined): TimerDatapoint[] {
  const dps = target?.datapoints || [];
  if (editingTimerKind === "cooling") return dps.filter((d) => d.kind === "cooling");
  if (editingTimerKind === "valloxTemp") return dps.filter((d) => d.kind === "valloxTemp");
  if (editingTimerKind === "baos") return dps.filter((d) => d.kind !== "cooling" && d.kind !== "valloxTemp");
  return dps;
}

function isValloxTempLimitReached(): boolean {
  return editingTimerKind === null
    && (getStateRef()?.valloxTempTimers || []).length >= VALLOX_TEMP_MAX_TIMERS;
}

function isDatapointOptionDisabled(dp: TimerDatapoint | null | undefined): boolean {
  return dp?.kind === "valloxTemp" && isValloxTempLimitReached();
}

function getSelectedTimerTarget(): TimerTarget {
  const targets = getTimerTargets();
  return targets.find((t) => t.roomId === addTimerRoomId) || targets[0];
}

function getSelectedTimerDatapoint(): TimerDatapoint | null {
  const dps = getAvailableDatapoints(getSelectedTimerTarget());
  if (dps.length <= 1) return dps[0] || null;
  const selVal = $<HTMLSelectElement>("timer-dp-select")?.value;
  return dps.find((d) => getDatapointKey(d) === selVal && !isDatapointOptionDisabled(d))
    || dps.find((d) => !isDatapointOptionDisabled(d))
    || dps[0];
}

function setAddTimerBoolValue(val: boolean): void {
  addTimerBoolValue = val;
  const trueBtn = $("btn-timer-bool-true");
  const falseBtn = $("btn-timer-bool-false");
  if (trueBtn) trueBtn.className = "seg-btn" + (val ? " active-home" : "");
  if (falseBtn) falseBtn.className = "seg-btn" + (!val ? " active-away" : "");
}

function coerceBoolValue(val: unknown, defaultVal = true): boolean {
  if (val === undefined || val === null) return defaultVal;
  if (typeof val === "boolean") return val;
  if (typeof val === "number") return val !== 0;
  const s = String(val).trim().toLowerCase();
  if (s === "true" || s === "1" || s === "on") return true;
  if (s === "false" || s === "0" || s === "off") return false;
  return Boolean(val);
}

function updateAddTimerValueUI(presetValue?: unknown): void {
  const dp = getSelectedTimerDatapoint();
  const tempWrap = $("timer-val-temp-wrap");
  const durWrap = $("timer-val-duration-wrap");
  const boolWrap = $("timer-val-bool-wrap");
  const valLabel = $("timer-val-label");

  const tempInp = $<HTMLInputElement>("timer-temp-val");
  const durInp = $<HTMLInputElement>("timer-dur-val");

  if (!dp) {
    tempWrap?.classList.add("hidden");
    durWrap?.classList.add("hidden");
    boolWrap?.classList.add("hidden");
    if (tempInp) tempInp.disabled = true;
    if (durInp) durInp.disabled = true;
    return;
  }

  if (dp.kind === "cooling") {
    tempWrap?.classList.add("hidden");
    boolWrap?.classList.add("hidden");
    durWrap?.classList.remove("hidden");
    if (tempInp) tempInp.disabled = true;
    if (durInp) durInp.disabled = false;
    if (valLabel) {
      valLabel.textContent = "Duration (1–59 min)";
      valLabel.setAttribute("for", "timer-dur-val");
    }
    const rawMin = presetValue === undefined ? COOLING_DEFAULT_MINUTES : Math.round(Number(presetValue));
    const clamped = Number.isNaN(rawMin)
      ? COOLING_DEFAULT_MINUTES
      : Math.min(COOLING_MAX_MINUTES, Math.max(COOLING_MIN_MINUTES, rawMin));
    if (durInp) durInp.value = String(clamped);
  } else if (dp.kind === "valloxTemp" || dp.dpt === "9.001") {
    const isVx = dp.kind === "valloxTemp";
    tempWrap?.classList.remove("hidden");
    durWrap?.classList.add("hidden");
    boolWrap?.classList.add("hidden");
    if (tempInp) tempInp.disabled = false;
    if (durInp) durInp.disabled = true;
    if (valLabel) {
      valLabel.textContent = isVx ? "Target Temp (5–18 °C)" : "Target Value";
      valLabel.setAttribute("for", "timer-temp-val");
    }
    const minT = isVx ? VALLOX_TEMP_MIN : TEMP_MIN;
    const maxT = isVx ? VALLOX_TEMP_MAX : TEMP_MAX;
    if (tempInp) {
      tempInp.min = String(minT);
      tempInp.max = String(maxT);
      tempInp.step = isVx ? "0.5" : "0.1";
    }
    let rawVal = typeof presetValue === "number" ? presetValue : Number(presetValue);
    if (presetValue === undefined || Number.isNaN(rawVal)) {
      if (isVx) {
        const vx = getStateRef()?.connections?.vallox;
        rawVal = typeof vx?.homeTargetTempC === "number" ? vx.homeTargetTempC : VALLOX_TEMP_DEFAULT;
      } else {
        const room = (getStateRef()?.rooms || []).find((r) => r.id === addTimerRoomId);
        rawVal = typeof room?.setpoint === "number" ? room.setpoint : 21.5;
      }
    }
    if (tempInp) tempInp.value = Math.min(maxT, Math.max(minT, rawVal)).toFixed(1);
  } else {
    tempWrap?.classList.add("hidden");
    durWrap?.classList.add("hidden");
    boolWrap?.classList.remove("hidden");
    if (tempInp) tempInp.disabled = true;
    if (durInp) durInp.disabled = true;
    if (valLabel) {
      valLabel.textContent = "Target Value";
      valLabel.removeAttribute("for");
    }
    const trueBtn = $("btn-timer-bool-true");
    const falseBtn = $("btn-timer-bool-false");
    if (trueBtn) trueBtn.textContent = dp.trueLabel || "Home";
    if (falseBtn) falseBtn.textContent = dp.falseLabel || "Away";
    setAddTimerBoolValue(coerceBoolValue(presetValue, true));
  }
}

function formatDpOptionLabel(dp: TimerDatapoint, disabled = false): string {
  if (dp.kind === "cooling") return `${escapeHtml(dp.label)} (Vallox · App Timer)`;
  if (dp.kind === "valloxTemp") {
    return disabled
      ? `${escapeHtml(dp.label)} (Max ${VALLOX_TEMP_MAX_TIMERS} reached)`
      : `${escapeHtml(dp.label)} (App Timer)`;
  }
  return `${escapeHtml(dp.label)} (DP ${escapeHtml(dp.dpId)} · ${escapeHtml(dp.ga)})`;
}

function updateAddTimerDatapointUI(presetDpKey: number | string | null = null, presetValue?: unknown): void {
  const dps = getAvailableDatapoints(getSelectedTimerTarget());
  const staticEl = $("timer-dp-static");
  const selectEl = $<HTMLSelectElement>("timer-dp-select");

  if (dps.length === 0) {
    if (staticEl) {
      staticEl.innerHTML = `<span class="text-muted">No datapoints available</span>`;
      staticEl.classList.remove("hidden");
    }
    if (selectEl) {
      selectEl.classList.add("hidden");
      selectEl.innerHTML = "";
    }
  } else if (dps.length === 1) {
    const dp = dps[0];
    if (staticEl) {
      if (dp.kind === "cooling") {
        staticEl.innerHTML = `<span>${escapeHtml(dp.label)} (Vallox · App Timer)</span><span class="mono static-field-meta is-cool">A_CYC_EXTRA_TIMER</span>`;
      } else if (dp.kind === "valloxTemp") {
        staticEl.innerHTML = `<span>${escapeHtml(dp.label)}</span><span class="mono static-field-meta is-boost">20508 / 20502</span>`;
      } else {
        staticEl.innerHTML = `<span>${escapeHtml(dp.label)}</span><span class="mono static-field-meta text-muted">DP ${escapeHtml(dp.dpId)} · ${escapeHtml(dp.ga)}</span>`;
      }
      staticEl.classList.remove("hidden");
    }
    selectEl?.classList.add("hidden");
  } else {
    staticEl?.classList.add("hidden");
    if (selectEl) {
      selectEl.classList.remove("hidden");
      selectEl.innerHTML = dps
        .map((dp) => {
          const disabled = isDatapointOptionDisabled(dp);
          return `<option value="${escapeHtml(getDatapointKey(dp))}"${disabled ? " disabled" : ""}>${formatDpOptionLabel(dp, disabled)}</option>`;
        })
        .join("");
      if (presetDpKey != null && dps.some((dp) => getDatapointKey(dp) === String(presetDpKey) && !isDatapointOptionDisabled(dp))) {
        selectEl.value = String(presetDpKey);
      } else {
        const firstEnabled = dps.find((dp) => !isDatapointOptionDisabled(dp));
        if (firstEnabled) {
          selectEl.value = getDatapointKey(firstEnabled);
        }
      }
    }
  }

  updateAddTimerValueUI(presetValue);
}

function renderAddTimerRoomPills(): void {
  let targets = getTimerTargets();
  if (editingTimerKind === "cooling" || editingTimerKind === "valloxTemp") {
    targets = targets.filter((t) => t.roomId === "apartment");
  }
  const wrap = $("timer-room-pills");
  if (!wrap) return;
  wrap.innerHTML = "";
  for (const t of targets) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "room-pill" + (t.roomId === addTimerRoomId ? " active" : "");
    btn.textContent = t.name;
    btn.addEventListener("click", () => {
      addTimerRoomId = t.roomId;
      renderAddTimerRoomPills();
      updateAddTimerDatapointUI();
    });
    wrap.appendChild(btn);
  }
}

function setSelectedDays(days: readonly string[]): void {
  const set = new Set((days || []).map((d) => String(d).toLowerCase()));
  $("timer-days-grid")?.querySelectorAll<HTMLElement>(".day-pill").forEach((btn) => {
    btn.classList.toggle("active", Boolean(btn.dataset.day && set.has(btn.dataset.day)));
  });
}

function getSelectedDays(): string[] {
  const days: string[] = [];
  $("timer-days-grid")?.querySelectorAll<HTMLElement>(".day-pill.active").forEach((btn) => {
    if (btn.dataset.day) days.push(btn.dataset.day);
  });
  return days;
}

export function openAddTimerModal(preferredRoomId?: string): void {
  const targets = getTimerTargets();
  activeModalToken++;
  editingTimerId = null;
  editingTimerKind = null;
  addTimerRoomId = preferredRoomId && targets.some((t) => t.roomId === preferredRoomId)
    ? preferredRoomId
    : targets[0].roomId;

  const titleEl = $("add-timer-title");
  if (titleEl) titleEl.textContent = "Add Weekly Timer";
  const subEl = $("add-timer-subtitle");
  if (subEl) subEl.textContent = "Created active · Starts immediately";
  const submitBtn = $<HTMLButtonElement>("btn-submit-add-timer");
  if (submitBtn) {
    submitBtn.textContent = "Create Timer";
    submitBtn.disabled = false;
  }
  const nameInp = $<HTMLInputElement>("timer-name");
  if (nameInp) nameInp.value = "";
  const timeInp = $<HTMLInputElement>("timer-time");
  if (timeInp) timeInp.value = "07:00";
  setSelectedDays(ALL_DAYS);
  renderAddTimerRoomPills();
  updateAddTimerDatapointUI();
  $("modal-add-timer")?.classList.remove("hidden");
  setTimeout(() => $<HTMLInputElement>("timer-name")?.focus(), 20);
}

export function openEditTimerModal(timer: WeeklyTimer): void {
  const kind: TimerKind = timer.kind && TIMER_KINDS[timer.kind] ? timer.kind : "baos";
  const kindCfg = TIMER_KINDS[kind];
  const targets = getTimerTargets();
  activeModalToken++;
  editingTimerId = timer.id;
  editingTimerKind = kind;

  if (kindCfg.isAppTimer) {
    addTimerRoomId = "apartment";
  } else {
    let matchedTarget = targets.find((t) => t.roomId === timer.roomId);
    if (!matchedTarget && timer.targetDpId != null) {
      matchedTarget = targets.find((t) =>
        (t.datapoints || []).some((dp) => !dp.kind && dp.dpId === timer.targetDpId));
    }
    addTimerRoomId = matchedTarget ? matchedTarget.roomId : targets[0].roomId;
  }

  const titleEl = $("add-timer-title");
  if (titleEl) titleEl.textContent = kindCfg.editTitle;
  const subEl = $("add-timer-subtitle");
  if (subEl) subEl.textContent = kindCfg.editSubtitle;
  const submitBtn = $<HTMLButtonElement>("btn-submit-add-timer");
  if (submitBtn) {
    submitBtn.textContent = "Save Changes";
    submitBtn.disabled = false;
  }
  const nameInp = $<HTMLInputElement>("timer-name");
  if (nameInp) nameInp.value = timer.description || "";

  const hh = String(timer.hour != null ? timer.hour : 7).padStart(2, "0");
  const mm = String(timer.minute != null ? timer.minute : 0).padStart(2, "0");
  const timeInp = $<HTMLInputElement>("timer-time");
  if (timeInp) timeInp.value = `${hh}:${mm}`;

  const days = Array.isArray(timer.daysOfWeek) && timer.daysOfWeek.length ? timer.daysOfWeek : ALL_DAYS;
  setSelectedDays(days);
  renderAddTimerRoomPills();
  const presetKey = kind === "cooling"
    ? COOLING_DP_KEY
    : (kind === "valloxTemp" ? VALLOX_TEMP_DP_KEY : (timer.targetDpId ?? null));
  const presetVal = kind === "cooling"
    ? timer.durationMinutes
    : (kind === "valloxTemp" ? timer.targetTempC : timer.targetValue);
  updateAddTimerDatapointUI(presetKey, presetVal);
  $("modal-add-timer")?.classList.remove("hidden");
  setTimeout(() => $<HTMLInputElement>("timer-name")?.focus(), 20);
}

function closeAddTimerModal(): void {
  activeModalToken++;
  editingTimerId = null;
  editingTimerKind = null;
  const submitBtn = $<HTMLButtonElement>("btn-submit-add-timer");
  if (submitBtn) submitBtn.disabled = false;
  $("modal-add-timer")?.classList.add("hidden");
}

export function openDeleteTimerModal(timer: WeeklyTimer): void {
  activeDeleteModalToken++;
  pendingDeleteTimer = timer;
  const confirmBtn = $<HTMLButtonElement>("btn-confirm-delete-timer");
  if (confirmBtn) confirmBtn.disabled = false;
  const kindCfg = (timer.kind && TIMER_KINDS[timer.kind]) || TIMER_KINDS.baos;
  const name = timer.description || ("Timer #" + timer.id);
  const detail = `${timer.timeFormatted || "—"} · ${timer.formattedValue ?? timer.targetValue ?? "—"}`;
  const msgEl = $("delete-timer-msg");
  if (msgEl) {
    msgEl.innerHTML = `Delete timer <strong>${escapeHtml(name)}</strong> (${escapeHtml(detail)})? This will permanently remove it from ${escapeHtml(kindCfg.deleteLocation)}.`;
  }
  $("modal-delete-timer")?.classList.remove("hidden");
}

function closeDeleteTimerModal(): void {
  activeDeleteModalToken++;
  pendingDeleteTimer = null;
  const confirmBtn = $<HTMLButtonElement>("btn-confirm-delete-timer");
  if (confirmBtn) confirmBtn.disabled = false;
  $("modal-delete-timer")?.classList.add("hidden");
}

function buildValidatedSubmission(
  dp: TimerDatapoint,
  name: string,
  days: string[],
  hour: number,
  minute: number
): { kind: TimerKind; payload: Record<string, unknown> } {
  if (dp.kind === "cooling") {
    const durationMinutes = Math.round(Number($<HTMLInputElement>("timer-dur-val")?.value));
    if (Number.isNaN(durationMinutes)
        || durationMinutes < COOLING_MIN_MINUTES
        || durationMinutes > COOLING_MAX_MINUTES) {
      throw new Error(`Cooling duration must be between ${COOLING_MIN_MINUTES} and ${COOLING_MAX_MINUTES} minutes`);
    }
    return { kind: "cooling", payload: { name, durationMinutes, days, hour, minute } };
  }
  if (dp.kind === "valloxTemp") {
    if (isValloxTempLimitReached()) {
      throw new Error(`Maximum of ${VALLOX_TEMP_MAX_TIMERS} Vallox Target Temp timers allowed`);
    }
    let targetTemp = Number($<HTMLInputElement>("timer-temp-val")?.value);
    if (Number.isNaN(targetTemp) || targetTemp < VALLOX_TEMP_MIN || targetTemp > VALLOX_TEMP_MAX) {
      throw new Error(`Vallox target temp must be between ${VALLOX_TEMP_MIN.toFixed(1)} and ${VALLOX_TEMP_MAX.toFixed(1)} °C`);
    }
    targetTemp = Math.round(targetTemp * 2) / 2;
    return { kind: "valloxTemp", payload: { name, targetTemp, days, hour, minute } };
  }
  let value: number | boolean;
  if (dp.dpt === "9.001") {
    value = Number($<HTMLInputElement>("timer-temp-val")?.value);
    if (Number.isNaN(value) || value < TEMP_MIN || value > TEMP_MAX) {
      throw new Error(`Temperature must be between ${TEMP_MIN.toFixed(1)} and ${TEMP_MAX.toFixed(1)} °C`);
    }
    value = Math.round(value * 10) / 10;
  } else {
    value = addTimerBoolValue;
  }
  return { kind: "baos", payload: { name, dpId: dp.dpId, value, days, hour, minute } };
}

export function initTimerModals(getState: () => AppState | null): void {
  getStateRef = getState;

  $("btn-open-add-timer")?.addEventListener("click", () => openAddTimerModal("vannituba"));
  $("btn-close-add-timer")?.addEventListener("click", closeAddTimerModal);
  $("btn-cancel-add-timer")?.addEventListener("click", closeAddTimerModal);
  $("modal-add-timer")?.addEventListener("click", (e) => {
    if (e.target === $("modal-add-timer")) closeAddTimerModal();
  });

  $("timer-dp-select")?.addEventListener("change", () => updateAddTimerValueUI());
  $("btn-timer-bool-true")?.addEventListener("click", () => setAddTimerBoolValue(true));
  $("btn-timer-bool-false")?.addEventListener("click", () => setAddTimerBoolValue(false));

  const stepTemp = (dir: number) => {
    const dp = getSelectedTimerDatapoint();
    const isVx = dp?.kind === "valloxTemp";
    const minT = isVx ? VALLOX_TEMP_MIN : TEMP_MIN;
    const maxT = isVx ? VALLOX_TEMP_MAX : TEMP_MAX;
    const inp = $<HTMLInputElement>("timer-temp-val");
    if (!inp) return;
    const parsed = Number(inp.value);
    const cur = (inp.value !== "" && !Number.isNaN(parsed)) ? parsed : (isVx ? VALLOX_TEMP_DEFAULT : 21.0);
    const next = Math.round((cur + dir * 0.5) * 2) / 2;
    inp.value = Math.min(maxT, Math.max(minT, next)).toFixed(1);
  };
  $("btn-timer-temp-down")?.addEventListener("click", () => stepTemp(-1));
  $("btn-timer-temp-up")?.addEventListener("click", () => stepTemp(1));

  const stepDur = (dir: number) => {
    const inp = $<HTMLInputElement>("timer-dur-val");
    if (!inp) return;
    const parsed = Math.round(Number(inp.value));
    const cur = (inp.value !== "" && !Number.isNaN(parsed)) ? parsed : COOLING_DEFAULT_MINUTES;
    inp.value = String(Math.min(COOLING_MAX_MINUTES, Math.max(COOLING_MIN_MINUTES, cur + dir)));
  };
  $("btn-timer-dur-down")?.addEventListener("click", () => stepDur(-1));
  $("btn-timer-dur-up")?.addEventListener("click", () => stepDur(1));

  $("timer-days-grid")?.querySelectorAll(".day-pill").forEach((btn) => {
    btn.addEventListener("click", () => btn.classList.toggle("active"));
  });

  document.querySelectorAll<HTMLElement>("[data-day-preset]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const p = btn.dataset.dayPreset;
      if (p === "all") setSelectedDays(ALL_DAYS);
      else if (p === "weekdays") setSelectedDays(["mon", "tue", "wed", "thu", "fri"]);
      else if (p === "weekends") setSelectedDays(["sat", "sun"]);
    });
  });

  $("form-add-timer")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const submitBtn = $<HTMLButtonElement>("btn-submit-add-timer");
    if (!submitBtn || submitBtn.disabled) return;

    const name = ($<HTMLInputElement>("timer-name")?.value || "").trim();
    const days = getSelectedDays();
    const dp = getSelectedTimerDatapoint();
    const parts = ($<HTMLInputElement>("timer-time")?.value || "").split(":");
    const hour = parts[0] !== "" ? Number(parts[0]) : Number.NaN;
    const minute = parts.length === 2 && parts[1] !== "" ? Number(parts[1]) : Number.NaN;

    if (!name) return toast("Please enter a timer name", "err");
    if (!days.length) return toast("Select at least one day of the week", "err");
    if (!dp || !Number.isInteger(hour) || !Number.isInteger(minute)
        || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
      return toast("Please enter a valid time (HH:MM)", "err");
    }

    submitBtn.disabled = true;
    const isEdit = editingTimerId !== null;
    const targetId = editingTimerId;
    const modalToken = activeModalToken;
    try {
      const { kind, payload } = buildValidatedSubmission(dp, name, days, hour, minute);
      const kindCfg = TIMER_KINDS[kind];
      if (isEdit && targetId !== null) {
        await apiPut(kindCfg.itemEndpoint(targetId), payload);
      } else {
        await apiPost(kindCfg.collectionEndpoint, payload);
      }
      if (modalToken === activeModalToken) {
        closeAddTimerModal();
      }
      toast(isEdit ? `Timer "${name}" updated` : `Timer "${name}" created`);
    } catch (err) {
      toast(errorMessage(err), "err");
    } finally {
      if (modalToken === activeModalToken) {
        submitBtn.disabled = false;
      }
    }
  });

  $("btn-close-delete-timer")?.addEventListener("click", closeDeleteTimerModal);
  $("btn-cancel-delete-timer")?.addEventListener("click", closeDeleteTimerModal);
  $("modal-delete-timer")?.addEventListener("click", (e) => {
    if (e.target === $("modal-delete-timer")) closeDeleteTimerModal();
  });
  $("btn-confirm-delete-timer")?.addEventListener("click", async () => {
    if (!pendingDeleteTimer) return;
    const t = pendingDeleteTimer;
    const kindCfg = (t.kind && TIMER_KINDS[t.kind]) || TIMER_KINDS.baos;
    const btn = $<HTMLButtonElement>("btn-confirm-delete-timer");
    if (!btn) return;
    const deleteToken = activeDeleteModalToken;
    btn.disabled = true;
    try {
      await apiDelete(kindCfg.itemEndpoint(t.id));
      if (deleteToken === activeDeleteModalToken) {
        closeDeleteTimerModal();
      }
      toast(`Deleted timer "${t.description || t.id}"`);
    } catch (err) {
      toast(errorMessage(err), "err");
    } finally {
      if (deleteToken === activeDeleteModalToken) {
        btn.disabled = false;
      }
    }
  });

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      closeAddTimerModal();
      closeDeleteTimerModal();
    }
  });
}
