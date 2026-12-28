import { apiPost } from "../core/api.ts";
import { $, errorMessage, toast } from "../core/dom.ts";
import {
  formatDateTimeInZone,
  formatWallUtcMs,
  instantToWallUtcMs,
  parseWallDateTimeToUtcMs,
  resolveTimeZone,
  zonedDateTimeToEpochMs
} from "../core/time.ts";

const VACATION_REFRESH_START_OFFSET_MIN = 5;
const VACATION_REFRESH_END_DURATION_MIN = 60;

let storeRef: Store | null = null;

interface VacationUiState {
  draftEnabled: boolean;
  draftStart: string;
  draftEnd: string;
  editingDraft: boolean;
  saving: boolean;
  bound: boolean;
  lastLiveKey: string | null;
}

const vacationState: VacationUiState = {
  draftEnabled: false,
  draftStart: "",
  draftEnd: "",
  editingDraft: false,
  saving: false,
  bound: false,
  lastLiveKey: null
};

function resolveSettingsTimeZone(explicitTz?: unknown): string | null {
  return resolveTimeZone(explicitTz !== undefined ? explicitTz : storeRef?.getState()?.server?.timeZone);
}

function getLiveVacationMode(): VacationModeState {
  return storeRef?.getState()?.apartment?.vacationMode || {};
}

function updateVacationModeSlice(res: VacationModeState): void {
  storeRef?.update((prev) => ({
    ...prev,
    apartment: { ...(prev.apartment || {}), vacationMode: res }
  }), ["apartment"]);
}

export function parseLocalDateTimeInput(raw: unknown, timeZone?: unknown): number {
  return zonedDateTimeToEpochMs(raw, resolveSettingsTimeZone(timeZone));
}

export function refreshPastVacationDraftDates({
  draftStart = "",
  draftEnd = "",
  now = new Date(),
  timeZone
}: {
  draftStart?: string;
  draftEnd?: string;
  now?: Date | number | string;
  timeZone?: unknown;
} = {}): { draftStart: string; draftEnd: string } {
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

export function formatVacationDuration(startAt: unknown, endAt: unknown): string {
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

  const parts: string[] = [];
  if (days > 0) parts.push(`${days} ${days === 1 ? "day" : "days"}`);
  if (hours > 0) parts.push(`${hours} ${hours === 1 ? "hour" : "hours"}`);
  if (minutes > 0) parts.push(`${minutes} ${minutes === 1 ? "minute" : "minutes"}`);
  return parts.join(" ");
}

export interface VacationValidationResult {
  valid: boolean;
  dirty: boolean;
  canSave: boolean;
  isError: boolean;
  hint: string;
}

export function validateVacationDraft({
  draftEnabled,
  draftStart,
  draftEnd,
  live = {},
  now = new Date(),
  timeZone
}: {
  draftEnabled?: boolean;
  draftStart?: string;
  draftEnd?: string;
  live?: VacationModeState;
  now?: Date | number | string;
  timeZone?: unknown;
}): VacationValidationResult {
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

function vacationLiveKey(vm: VacationModeState = {}): string {
  return `${Boolean(vm.enabled)}|${vm.startAt || ""}|${vm.endAt || ""}|${vm.phase || "off"}`;
}

function syncVacationFromLive(live: VacationModeState = {}, force = false): void {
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

function formatVacationDisplayTime(raw: unknown): string {
  return typeof raw === "string" && raw.trim() ? raw.trim().replace("T", " ") : "";
}

function renderVacationModeCard(live: VacationModeState = {}, { syncInputs = true }: { syncInputs?: boolean } = {}): void {
  const toggle = $<HTMLInputElement>("toggle-vacation-mode");
  const startInput = $<HTMLInputElement>("input-vacation-start");
  const endInput = $<HTMLInputElement>("input-vacation-end");
  const saveBtn = $<HTMLButtonElement>("btn-vacation-save");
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

function bindVacationModeCard(): void {
  if (vacationState.bound) return;
  const toggle = $<HTMLInputElement>("toggle-vacation-mode");
  const startInput = $<HTMLInputElement>("input-vacation-start");
  const endInput = $<HTMLInputElement>("input-vacation-end");
  const saveBtn = $<HTMLButtonElement>("btn-vacation-save");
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
      const res = await apiPost<VacationModeResponse>("/api/apartment/vacation-mode", { enabled: false });
      syncVacationFromLive(res, true);
      updateVacationModeSlice(res);
      toast(wasActive ? "Vacation Mode disabled · Vannituba & Elutuba set to Home" : "Vacation Mode disabled");
    } catch (e) {
      vacationState.draftEnabled = true;
      toggle.checked = true;
      toast(errorMessage(e), "err");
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
      const res = await apiPost<VacationModeResponse>("/api/apartment/vacation-mode", payload);
      syncVacationFromLive(res, true);
      updateVacationModeSlice(res);
      toast("Saved Vacation Mode");
    } catch (e) {
      toast(errorMessage(e), "err");
    } finally {
      vacationState.saving = false;
      renderVacationModeCard(getLiveVacationMode());
    }
  });
}

export function renderVacationMode(live: VacationModeState = {}): void {
  bindVacationModeCard();
  syncVacationFromLive(live, false);
  renderVacationModeCard(live);
}

export function initVacationMode(store: Store): void {
  storeRef = store;
  bindVacationModeCard();
}
