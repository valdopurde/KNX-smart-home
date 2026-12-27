import { ALL_DAYS, DAY_LABELS, escapeHtml, JS_DAY_TO_KEY, resolveRoomColor, timerRunsOnDay } from "../core/dom.ts";
import { getZonedParts } from "../core/time.ts";

export const COOLING_MIN_MINUTES = 1;
export const COOLING_MAX_MINUTES = 59;
export const COOLING_DEFAULT_MINUTES = 25;
export const COOLING_DP_KEY = "cooling";

export const VALLOX_TEMP_MIN = 5.0;
export const VALLOX_TEMP_MAX = 18.0;
export const VALLOX_TEMP_DEFAULT = 18.0;
export const VALLOX_TEMP_DP_KEY = "vallox-temp";
export const VALLOX_TEMP_MAX_TIMERS = 2;

export interface TimerKindConfig {
  collectionEndpoint: string;
  itemEndpoint: (id: number | string) => string;
  enabledEndpoint: (id: number | string) => string;
  editTitle: string;
  editSubtitle: string;
  deleteLocation: string;
  isAppTimer: boolean;
  formatTarget: (t: WeeklyTimer) => string;
  formatTargetLabel: (t: WeeklyTimer) => string;
  badgeHtml: (t: WeeklyTimer) => string;
}

export const TIMER_KINDS: Record<string, TimerKindConfig> = {
  baos: {
    collectionEndpoint: "/api/timers",
    itemEndpoint: (id) => `/api/timers/${id}`,
    enabledEndpoint: (id) => `/api/timers/${id}/enabled`,
    editTitle: "Edit Weekly Timer",
    editSubtitle: "Weekly BAOS schedule",
    deleteLocation: "KNX IP BAOS 777",
    isAppTimer: false,
    formatTarget: (t) => (t.roomName ? `${t.roomName} · ${t.targetLabel}` : (t.targetLabel || "—")),
    formatTargetLabel: (t) => t.targetLabel || "—",
    badgeHtml: (t) => (t.targetGa ? ` <span class="mono text-muted">(${escapeHtml(t.targetGa)})</span>` : "")
  },
  cooling: {
    collectionEndpoint: "/api/cooling-timers",
    itemEndpoint: (id) => `/api/cooling-timers/${id}`,
    enabledEndpoint: (id) => `/api/cooling-timers/${id}/enabled`,
    editTitle: "Edit Cooling Timer",
    editSubtitle: "App-managed Vallox schedule (knx-state.json)",
    deleteLocation: "the local app schedule (knx-state.json)",
    isAppTimer: true,
    formatTarget: (t) => `${t.roomName || "Korter"} · ${t.targetLabel || "Cooling"}`,
    formatTargetLabel: (t) => t.targetLabel || "Cooling",
    badgeHtml: () => ` <span class="pill pill-cool pill-app">App</span>`
  },
  valloxTemp: {
    collectionEndpoint: "/api/vallox-temp-timers",
    itemEndpoint: (id) => `/api/vallox-temp-timers/${id}`,
    enabledEndpoint: (id) => `/api/vallox-temp-timers/${id}/enabled`,
    editTitle: "Edit Vallox Target Temp Timer",
    editSubtitle: "App-managed Vallox schedule (knx-state.json)",
    deleteLocation: "the local app schedule (knx-state.json)",
    isAppTimer: true,
    formatTarget: (t) => `${t.roomName || "Korter"} · ${t.targetLabel || "Vallox Target Temp"}`,
    formatTargetLabel: (t) => t.targetLabel || "Vallox Target Temp",
    badgeHtml: () => ` <span class="pill pill-boost pill-app pill-app-boxed">App</span>`
  }
};

export interface TimerRoomInfo {
  key: string;
  roomId: string | null;
  roomName: string | null;
  displayName: string;
  color: string;
  colorClass: string;
}

export interface TimerRoomGroup extends TimerRoomInfo {
  timers: WeeklyTimer[];
}

export interface NextTimerInfo {
  insertBeforeIndex: number;
  nextIndices: number[];
  dayOffset: number;
  dayKey: DayKey;
  nowMinutes: number;
  nowFormatted: string;
  nextTimeFormatted: string;
  nextDayLabel: string | null;
}

export function getTimerRoomInfo(
  timer: WeeklyTimer | null | undefined,
  roomColorMap: Map<string, RoomColorInfo> | null = null,
  fallbackIdx: number | null = null
): TimerRoomInfo {
  const rawRoomId = timer?.roomId != null ? String(timer.roomId).trim().toLowerCase() : "";
  const rawRoomName = timer?.roomName != null ? String(timer.roomName).trim() : "";
  const key = rawRoomId || (rawRoomName ? rawRoomName.toLowerCase() : "other");
  const displayName = rawRoomName || "Other";
  const resolved = key === "other"
    ? resolveRoomColor(null, null, null)
    : resolveRoomColor(rawRoomId || key, roomColorMap, fallbackIdx);
  return {
    key,
    roomId: rawRoomId || null,
    roomName: rawRoomName || null,
    displayName,
    color: resolved.color,
    colorClass: resolved.colorClass
  };
}

export function timerTimeSeconds(timer: WeeklyTimer | null | undefined): number {
  if (!timer || typeof timer.hour !== "number" || typeof timer.minute !== "number") {
    return Number.POSITIVE_INFINITY;
  }
  const sec = typeof timer.second === "number" ? timer.second : 0;
  return timer.hour * 3600 + timer.minute * 60 + sec;
}

function formatHourMinute(hour: number, minute: number): string {
  return `${String(hour).padStart(2, "0")}:${String(minute).padStart(2, "0")}`;
}

export function findNextTimerInGroup(
  timers: readonly WeeklyTimer[],
  now: Date = new Date(),
  timeZone?: unknown
): NextTimerInfo | null {
  if (!Array.isArray(timers) || !timers.length) return null;
  const safeNow = now instanceof Date && !Number.isNaN(now.getTime()) ? now : new Date();
  const parts = getZonedParts(safeNow, timeZone);
  const todayKey = JS_DAY_TO_KEY[parts.dayOfWeek];
  const todayAllIdx = ALL_DAYS.indexOf(todayKey);
  if (todayAllIdx < 0) return null;

  const nowMinutes = parts.hour * 60 + parts.minute;
  const nowFormatted = formatHourMinute(parts.hour, parts.minute);

  for (let dayOffset = 0; dayOffset <= 7; dayOffset++) {
    const dayKey = ALL_DAYS[(todayAllIdx + dayOffset) % 7];
    let bestMin = Number.POSITIVE_INFINITY;
    let bestIndex = -1;
    let matchingIndices: number[] = [];

    for (let i = 0; i < timers.length; i++) {
      const t = timers[i];
      if (t?.enabled !== true) continue;
      if (typeof t.hour !== "number" || typeof t.minute !== "number") continue;
      if (!timerRunsOnDay(t, dayKey, { defaultAllDays: !t?.kind || t.kind === "baos" })) continue;

      const timerMin = t.hour * 60 + t.minute;
      if (dayOffset === 0 && timerMin <= nowMinutes) continue;
      if (dayOffset === 7 && timerMin > nowMinutes) continue;

      if (timerMin < bestMin) {
        bestMin = timerMin;
        bestIndex = i;
        matchingIndices = [i];
      } else if (timerMin === bestMin) {
        matchingIndices.push(i);
      }
    }

    if (bestIndex >= 0) {
      const nextTimer = timers[bestIndex];
      return {
        insertBeforeIndex: bestIndex,
        nextIndices: matchingIndices,
        dayOffset,
        dayKey,
        nowMinutes,
        nowFormatted,
        nextTimeFormatted: nextTimer.timeFormatted || formatHourMinute(nextTimer.hour!, nextTimer.minute!),
        nextDayLabel: dayOffset === 0 ? null : (dayOffset === 1 ? "Tomorrow" : DAY_LABELS[dayKey])
      };
    }
  }
  return null;
}

export function groupTimersByRoom(
  timers: readonly WeeklyTimer[] | null | undefined,
  roomColorMap: Map<string, RoomColorInfo> | null = null
): TimerRoomGroup[] {
  const groups: TimerRoomGroup[] = [];
  const byKey = new Map<string, TimerRoomGroup>();
  let nextDynamicSlot = roomColorMap instanceof Map ? roomColorMap.size : 0;
  for (const t of timers || []) {
    const rawRoomId = t?.roomId != null ? String(t.roomId).trim().toLowerCase() : "";
    const rawRoomName = t?.roomName != null ? String(t.roomName).trim() : "";
    const key = rawRoomId || (rawRoomName ? rawRoomName.toLowerCase() : "other");
    let group = byKey.get(key);
    if (!group) {
      const hasKnownSlot = roomColorMap instanceof Map
        && (Boolean(rawRoomId && roomColorMap.has(rawRoomId)) || roomColorMap.has(key));
      const fallbackIdx = key !== "other" && !hasKnownSlot ? nextDynamicSlot++ : null;
      const room = getTimerRoomInfo(t, roomColorMap, fallbackIdx);
      group = { ...room, timers: [] };
      byKey.set(key, group);
      groups.push(group);
    }
    group.timers.push(t);
  }
  for (const group of groups) {
    group.timers.sort((a, b) => {
      const aSec = timerTimeSeconds(a);
      const bSec = timerTimeSeconds(b);
      if (aSec === bSec) return 0;
      return aSec < bSec ? -1 : 1;
    });
  }
  return groups;
}
