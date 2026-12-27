import { ALL_DAYS, DAY_LABELS, JS_DAY_TO_KEY, timerRunsOnDay } from "../core/dom.ts";
import { getZonedParts, resolveTimeZone, shiftCalendarDate } from "../core/time.ts";

export const VALLOX_TARGET_ID = "vallox-target";
export const FAN_PCT_ID = "fan-pct";
export const CO2_PPM_ID = "co2-ppm";
export const CELL_LOG_BUCKET_MIN = 10;

export interface ScheduleSegment {
  start: number;
  end: number;
  temp: number;
  label: string;
  isManual: boolean;
}

export interface ScheduleTransition {
  min: number;
  temp: number;
  label: string;
}

export interface FinetuneControlCutoff {
  min: number;
  scheduledMin: number;
  timeLabel: string;
  scheduledTimeLabel: string;
  triggered: boolean;
  isSkip: boolean;
  scheduledEndMin: number | null;
  savedMinutes: number | null;
}

export interface BuiltRoomSchedule {
  room: RoomState;
  timerCount: number;
  scheduledSegments: ScheduleSegment[];
  effectiveSegments: ScheduleSegment[];
  transitions: ScheduleTransition[];
}

export interface CoolingWindow {
  id: number | string;
  start: number;
  end: number;
  durationMinutes: number;
  label: string;
  fullRangeLabel: string;
  isCarryOver: boolean;
}

export interface BooleanLogWindow {
  start: number;
  end: number;
  durationMinutes: number;
  fullRangeLabel: string;
  sampleCount: number;
}

export interface TimedPoint {
  ts: number;
  min: number;
}

export interface TempPoint extends TimedPoint {
  temp: number;
}

export interface FanPctPoint extends TimedPoint {
  pct: number;
}

export interface Co2Point extends TimedPoint {
  ppm: number;
}

export interface CellBypassPoint extends TimedPoint {
  bypass: boolean;
}

export interface ValloxHeatingPoint extends TimedPoint {
  heating: boolean;
}

export interface RoomTempSeries {
  roomId: string;
  points: TempPoint[];
  runs: TempPoint[][];
}

export interface FanPctSeries {
  points: FanPctPoint[];
  runs: FanPctPoint[][];
}

export interface Co2Series {
  points: Co2Point[];
  runs: Co2Point[][];
}

export function fanPctToY(pct: number, padT: number, plotH: number, pctMin = 0, pctMax = 100): number {
  const span = Math.max(1, pctMax - pctMin);
  const clamped = Math.max(pctMin, Math.min(pctMax, pct));
  return padT + ((pctMax - clamped) / span) * plotH;
}

export function co2PpmToY(ppm: number, padT: number, plotH: number, co2Min = 400, co2Max = 1000): number {
  const span = Math.max(1, co2Max - co2Min);
  const clamped = Math.max(co2Min, Math.min(co2Max, ppm));
  return padT + ((co2Max - clamped) / span) * plotH;
}

export const MAX_TEMP_LOG_GAP_SEC = 1200; // split curve/band if samples are > 20 min apart
export const TEMP_LOG_RETENTION_MS = 7 * 24 * 3600 * 1000;
export { JS_DAY_TO_KEY };

export function resolveScheduleDay(
  selectedDay: DayKey,
  lastTodayKey: DayKey,
  currentTodayKey: DayKey
): { selectedDay: DayKey; lastTodayKey: DayKey; rolledOver: boolean } {
  if (currentTodayKey !== lastTodayKey) {
    return { selectedDay: currentTodayKey, lastTodayKey: currentTodayKey, rolledOver: true };
  }
  return { selectedDay, lastTodayKey, rolledOver: false };
}

export function isRoomHiddenByDefault(
  room: RoomState | null | undefined,
  heatingFinetune: HeatingFinetuneState | null = null
): boolean {
  if (room?.id === "elutuba" && heatingFinetune?.enabled === true && heatingFinetune?.controlMode === true) {
    return false;
  }
  return room?.home === false;
}

export function isValloxTargetHiddenByDefault(valloxTempTimers: readonly WeeklyTimer[] | null | undefined): boolean {
  return !Array.isArray(valloxTempTimers) || !valloxTempTimers.some((t) => t && t.enabled === true);
}

export function resolveLegendHidden(
  toggleId: string,
  rooms: readonly RoomState[] | null | undefined,
  overrides: Map<string, boolean> | null | undefined,
  valloxTempTimers: readonly WeeklyTimer[] = [],
  heatingFinetune: HeatingFinetuneState | null = null
): boolean {
  if (overrides && overrides.has(toggleId)) {
    return Boolean(overrides.get(toggleId));
  }
  if (toggleId === VALLOX_TARGET_ID) {
    return isValloxTargetHiddenByDefault(valloxTempTimers);
  }
  const room = Array.isArray(rooms) ? rooms.find((r) => r && r.id === toggleId) : null;
  return isRoomHiddenByDefault(room, heatingFinetune);
}

export function collectHiddenLegendIds(
  rooms: readonly RoomState[] | null | undefined,
  overrides: Map<string, boolean> | null | undefined,
  valloxTempTimers: readonly WeeklyTimer[] = [],
  heatingFinetune: HeatingFinetuneState | null = null
): string[] {
  const hidden = new Set<string>();
  if (Array.isArray(rooms)) {
    for (const r of rooms) {
      if (r && r.id && resolveLegendHidden(r.id, rooms, overrides, valloxTempTimers, heatingFinetune)) {
        hidden.add(r.id);
      }
    }
  }
  if (resolveLegendHidden(VALLOX_TARGET_ID, rooms, overrides, valloxTempTimers, heatingFinetune)) {
    hidden.add(VALLOX_TARGET_ID);
  }
  if (overrides) {
    for (const [id, isHidden] of overrides.entries()) {
      if (isHidden) hidden.add(id);
      else hidden.delete(id);
    }
  }
  return [...hidden].sort();
}

export function fmtMinutes(min: number): string {
  const clamped = Math.max(0, Math.min(1440, Math.round(min)));
  if (clamped === 1440) return "24:00";
  const h = Math.floor(clamped / 60);
  const m = clamped % 60;
  return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}`;
}

const FINETUNE_SKIP_CUTOFF_MIN = 5 * 60 + 30; // 05:30

function parseMinuteOfDay(raw: unknown): number | null {
  if (typeof raw === "number" && Number.isFinite(raw)) {
    const rounded = Math.round(raw);
    return rounded >= 0 && rounded <= 1439 ? rounded : null;
  }
  if (typeof raw === "string") {
    const m = /^(\d{1,2}):(\d{2})$/.exec(raw.trim());
    if (!m) return null;
    const h = Number(m[1]);
    const min = Number(m[2]);
    if (h >= 0 && h <= 23 && min >= 0 && min <= 59) {
      return h * 60 + min;
    }
  }
  return null;
}

/**
 * Resolves today's Heating Finetune Control mode Elutuba cutoff for the Home Graph.
 * Returns null unless viewing Today while Finetune is enabled in Control mode with a
 * prediction matching today's calendar date in the apartment timezone.
 */
export function resolveFinetuneControlCutoff(
  heatingFinetune: HeatingFinetuneState | null | undefined,
  isToday: boolean,
  nowMs = Date.now(),
  timeZone?: unknown
): FinetuneControlCutoff | null {
  if (
    !isToday ||
    !heatingFinetune ||
    heatingFinetune.enabled !== true ||
    heatingFinetune.controlMode !== true ||
    heatingFinetune.waitingForCycle === true ||
    !heatingFinetune.predictionDate
  ) {
    return null;
  }

  const tz = resolveTimeZone(timeZone);
  const parts = getZonedParts(nowMs, tz);
  const todayStr = `${parts.year}-${String(parts.month).padStart(2, "0")}-${String(parts.day).padStart(2, "0")}`;
  if (heatingFinetune.predictionDate !== todayStr) {
    return null;
  }

  const scheduledMin = parseMinuteOfDay(heatingFinetune.controlCutoffMin)
    ?? parseMinuteOfDay(heatingFinetune.controlCutoffTime);
  if (scheduledMin === null) {
    return null;
  }

  const triggered = heatingFinetune.controlCutoffTriggered === true;
  const executedMin = triggered ? parseMinuteOfDay(heatingFinetune.controlCutoffExecutedTime) : null;
  const effectiveMin = executedMin ?? scheduledMin;
  const scheduledEndMin = parseMinuteOfDay(heatingFinetune.currentScheduledEndMin)
    ?? parseMinuteOfDay(heatingFinetune.currentScheduledEndTime);
  const savedMinutes = scheduledEndMin !== null && scheduledEndMin > effectiveMin
    ? scheduledEndMin - effectiveMin
    : null;

  return {
    min: effectiveMin,
    scheduledMin,
    timeLabel: fmtMinutes(effectiveMin),
    scheduledTimeLabel: fmtMinutes(scheduledMin),
    triggered,
    isSkip: scheduledMin <= FINETUNE_SKIP_CUTOFF_MIN,
    scheduledEndMin,
    savedMinutes
  };
}

export function splitSegmentsAtMinute(
  segments: readonly ScheduleSegment[],
  splitMin: number
): { before: ScheduleSegment[]; after: ScheduleSegment[] } {
  const before: ScheduleSegment[] = [];
  const after: ScheduleSegment[] = [];
  for (const seg of segments) {
    if (seg.end <= splitMin) {
      before.push(seg);
    } else if (seg.start >= splitMin) {
      after.push(seg);
    } else {
      before.push({ ...seg, end: splitMin });
      after.push({ ...seg, start: splitMin });
    }
  }
  return { before, after };
}

function timerSortKey(t: WeeklyTimer): number {
  return (t.hour || 0) * 3600 + (t.minute || 0) * 60 + (typeof t.second === "number" ? t.second : 0);
}

export function buildRoomSchedule(
  room: RoomState,
  allTimers: readonly WeeklyTimer[] | null | undefined,
  dayKey: DayKey,
  isToday: boolean,
  curMin: number
): BuiltRoomSchedule {
  const roomTimers = (allTimers || []).filter((t): t is WeeklyTimer & { hour: number; minute: number; targetValue: number } =>
    t.enabled === true &&
    t.roomId === room.id &&
    t.dpt === "9.001" &&
    typeof t.targetValue === "number" &&
    typeof t.hour === "number" &&
    typeof t.minute === "number"
  );

  if (!roomTimers.length) {
    const sp = typeof room.setpoint === "number" ? room.setpoint : null;
    const segs: ScheduleSegment[] = sp != null
      ? [{ start: 0, end: 1440, temp: sp, label: "No active timers (constant)", isManual: false }]
      : [];
    return { room, timerCount: 0, scheduledSegments: segs, effectiveSegments: segs, transitions: [] };
  }

  const dayIdx = ALL_DAYS.indexOf(dayKey);
  let initialTemp = typeof room.setpoint === "number" ? room.setpoint : roomTimers[0].targetValue;
  let initialLabel = "Carry-over";
  for (let offset = 1; offset <= 7; offset++) {
    const prevKey = ALL_DAYS[(dayIdx - offset + 7) % 7];
    const prevTimers = roomTimers.filter((t) => timerRunsOnDay(t, prevKey));
    if (prevTimers.length) {
      prevTimers.sort((a, b) => timerSortKey(a) - timerSortKey(b));
      const lastPrev = prevTimers[prevTimers.length - 1];
      initialTemp = lastPrev.targetValue;
      initialLabel = `${lastPrev.description || "Timer"} (${DAY_LABELS[prevKey]} ${fmtMinutes(lastPrev.hour * 60 + lastPrev.minute)})`;
      break;
    }
  }

  const dayTimers = roomTimers
    .filter((t) => timerRunsOnDay(t, dayKey))
    .sort((a, b) => timerSortKey(a) - timerSortKey(b));

  const dedupEvents: ScheduleTransition[] = [];
  for (const t of dayTimers) {
    const min = Math.max(0, Math.min(1439, t.hour * 60 + t.minute));
    const ev: ScheduleTransition = { min, temp: t.targetValue, label: t.description || `Timer #${t.id}` };
    if (dedupEvents.length && dedupEvents[dedupEvents.length - 1].min === min) {
      dedupEvents[dedupEvents.length - 1] = ev;
    } else {
      dedupEvents.push(ev);
    }
  }

  const scheduled: ScheduleSegment[] = [];
  let curStart = 0;
  let curTemp = initialTemp;
  let curLabel = initialLabel;
  for (const ev of dedupEvents) {
    if (ev.min > curStart) {
      scheduled.push({ start: curStart, end: ev.min, temp: curTemp, label: curLabel, isManual: false });
    }
    curStart = ev.min;
    curTemp = ev.temp;
    curLabel = `${ev.label} (${fmtMinutes(ev.min)})`;
  }
  if (curStart < 1440) {
    scheduled.push({ start: curStart, end: 1440, temp: curTemp, label: curLabel, isManual: false });
  }

  let effective = scheduled;
  if (isToday && typeof room.setpoint === "number") {
    const activeIdx = scheduled.findIndex((seg) => curMin >= seg.start && curMin < seg.end);
    if (activeIdx >= 0 && Math.abs(room.setpoint - scheduled[activeIdx].temp) >= 0.05) {
      const seg = scheduled[activeIdx];
      const nextSegs: ScheduleSegment[] = [];
      for (let i = 0; i < scheduled.length; i++) {
        if (i !== activeIdx) {
          nextSegs.push(scheduled[i]);
        } else {
          if (curMin > seg.start) nextSegs.push({ ...seg, end: curMin });
          const untilText = seg.end < 1440 ? `Manual override until ${fmtMinutes(seg.end)}` : "Manual override";
          nextSegs.push({ start: curMin, end: seg.end, temp: room.setpoint, label: untilText, isManual: true });
        }
      }
      effective = nextSegs;
    }
  }

  return {
    room,
    timerCount: roomTimers.length,
    scheduledSegments: scheduled,
    effectiveSegments: effective,
    transitions: dedupEvents
  };
}

export function stepPathFromSegments(
  segments: readonly ScheduleSegment[],
  xOf: (min: number) => number,
  yOf: (val: number) => number
): string {
  if (!segments.length) return "";
  let d = `M ${xOf(segments[0].start).toFixed(1)} ${yOf(segments[0].temp).toFixed(1)}`;
  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i];
    if (i > 0) d += ` L ${xOf(seg.start).toFixed(1)} ${yOf(seg.temp).toFixed(1)}`;
    d += ` L ${xOf(seg.end).toFixed(1)} ${yOf(seg.temp).toFixed(1)}`;
  }
  return d;
}

export function areaPathFromSegments(
  segments: readonly ScheduleSegment[],
  xOf: (min: number) => number,
  yOf: (val: number) => number,
  baseY: number
): string {
  if (!segments.length) return "";
  const line = stepPathFromSegments(segments, xOf, yOf);
  const lastEnd = xOf(segments[segments.length - 1].end).toFixed(1);
  const firstStart = xOf(segments[0].start).toFixed(1);
  return `${line} L ${lastEnd} ${baseY.toFixed(1)} L ${firstStart} ${baseY.toFixed(1)} Z`;
}

export function valueAtMinute(segments: readonly ScheduleSegment[], min: number): ScheduleSegment | null {
  if (!segments.length) return null;
  for (const seg of segments) {
    if (min >= seg.start && min < seg.end) return seg;
  }
  return segments[segments.length - 1];
}

export function shouldRecomputeScheduleForTimeChange(
  seriesCache: readonly BuiltRoomSchedule[] | null | undefined,
  isToday: boolean,
  prevMin: number | null,
  curMin: number
): boolean {
  if (!isToday || !Array.isArray(seriesCache) || !seriesCache.length) {
    return false;
  }
  return seriesCache.some((s) => {
    if (s.effectiveSegments !== s.scheduledSegments) {
      return true;
    }
    if (prevMin == null) {
      return false;
    }
    return valueAtMinute(s.scheduledSegments, prevMin) !== valueAtMinute(s.scheduledSegments, curMin);
  });
}

export function buildValloxTempSchedule(
  valloxInfo: ValloxState | null | undefined,
  valloxTempTimers: readonly WeeklyTimer[] | null | undefined,
  dayKey: DayKey,
  isToday: boolean,
  curMin: number
): BuiltRoomSchedule {
  const currentTarget = typeof valloxInfo?.homeTargetTempC === "number"
    ? valloxInfo.homeTargetTempC
    : (typeof valloxInfo?.targetTempC === "number" ? valloxInfo.targetTempC : null);
  const pseudoRoom: RoomState = {
    id: VALLOX_TARGET_ID,
    name: "Vallox Target",
    setpoint: currentTarget
  };
  const normalizedTimers: WeeklyTimer[] = (valloxTempTimers || []).map((t) => ({
    ...t,
    roomId: VALLOX_TARGET_ID,
    dpt: "9.001",
    targetValue: typeof t.targetTempC === "number" ? t.targetTempC : t.targetValue
  }));
  return buildRoomSchedule(pseudoRoom, normalizedTimers, dayKey, isToday, curMin);
}

export function buildCoolingSchedule(
  coolingTimers: readonly WeeklyTimer[] | null | undefined,
  dayKey: DayKey
): CoolingWindow[] {
  const active = (coolingTimers || []).filter(
    (t): t is WeeklyTimer & { hour: number; minute: number; durationMinutes: number } =>
      t.enabled === true &&
      typeof t.hour === "number" &&
      typeof t.minute === "number" &&
      typeof t.durationMinutes === "number" &&
      t.durationMinutes > 0
  );
  if (!active.length) return [];

  const windows: CoolingWindow[] = [];
  const dayIdx = ALL_DAYS.indexOf(dayKey);
  if (dayIdx >= 0) {
    const prevKey = ALL_DAYS[(dayIdx - 1 + 7) % 7];
    for (const t of active) {
      if (!timerRunsOnDay(t, prevKey)) continue;
      const startMin = t.hour * 60 + t.minute;
      const endMin = startMin + t.durationMinutes;
      if (endMin > 1440) {
        const carryEnd = Math.min(1440, endMin - 1440);
        windows.push({
          id: t.id,
          start: 0,
          end: carryEnd,
          durationMinutes: t.durationMinutes,
          label: t.description || `Cooling #${t.id}`,
          fullRangeLabel: `${DAY_LABELS[prevKey]} ${fmtMinutes(startMin)}–${fmtMinutes(carryEnd)}`,
          isCarryOver: true
        });
      }
    }
  }

  for (const t of active) {
    if (!timerRunsOnDay(t, dayKey)) continue;
    const startMin = Math.max(0, Math.min(1439, t.hour * 60 + t.minute));
    const rawEnd = startMin + t.durationMinutes;
    const endMin = Math.min(1440, rawEnd);
    const rangeEndLabel = rawEnd > 1440 ? `${fmtMinutes(rawEnd - 1440)} (+1d)` : fmtMinutes(endMin);
    windows.push({
      id: t.id,
      start: startMin,
      end: endMin,
      durationMinutes: t.durationMinutes,
      label: t.description || `Cooling #${t.id}`,
      fullRangeLabel: `${fmtMinutes(startMin)}–${rangeEndLabel}`,
      isCarryOver: false
    });
  }

  windows.sort((a, b) => a.start - b.start || a.end - b.end || (Number(a.id) || 0) - (Number(b.id) || 0));
  return windows;
}

export function coolingAtMinute(coolingWindows: readonly CoolingWindow[] | null | undefined, min: number): CoolingWindow[] {
  if (!Array.isArray(coolingWindows) || !coolingWindows.length) return [];
  return coolingWindows.filter((w) => min >= w.start && min < w.end);
}

function collectDayLogEntries<T extends TimedPoint>(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs: number,
  extractPoint: (entry: RoomTempLogEntry, min: number) => T | null,
  timeZone?: unknown
): T[] {
  if (!Array.isArray(roomTempLog) || !roomTempLog.length) {
    return [];
  }
  const targetDayIdx = JS_DAY_TO_KEY.indexOf(dayKey);
  if (targetDayIdx < 0) {
    return [];
  }
  const tz = resolveTimeZone(timeZone);
  const nowParts = getZonedParts(nowMs, tz);
  const daysBack = (nowParts.dayOfWeek - targetDayIdx + 7) % 7;
  const target = shiftCalendarDate(nowParts.year, nowParts.month, nowParts.day, -daysBack);

  const cutoffSec = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 1000);
  const rawPoints: T[] = [];
  for (const entry of roomTempLog) {
    if (!entry || typeof entry.ts !== "number" || entry.ts < cutoffSec) continue;
    const p = getZonedParts(entry.ts * 1000, tz);
    if (p.year !== target.year || p.month !== target.month || p.day !== target.day) continue;
    const min = p.hour * 60 + p.minute;
    const pt = extractPoint(entry, min);
    if (pt) rawPoints.push(pt);
  }
  // Sort chronologically so repeated local hours during DST fall-back remain distinct
  // instead of overwriting the first pass and falsely splitting at the hour boundary.
  rawPoints.sort((a, b) => a.ts - b.ts);

  const points: T[] = [];
  for (const pt of rawPoints) {
    const prev = points.length ? points[points.length - 1] : null;
    if (prev && (prev.ts === pt.ts || (prev.min === pt.min && Math.abs(pt.ts - prev.ts) < 1800))) {
      points[points.length - 1] = pt;
    } else {
      points.push(pt);
    }
  }
  return points;
}

function buildBooleanLogSeries<K extends string>(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  fieldName: string,
  valueProp: K,
  dayKey: DayKey,
  nowMs: number,
  timeZone?: unknown
): { points: (TimedPoint & Record<K, boolean>)[]; windows: BooleanLogWindow[] } {
  type BoolPt = TimedPoint & Record<K, boolean>;
  const points = collectDayLogEntries<BoolPt>(roomTempLog, dayKey, nowMs, (entry, min) => {
    const val = entry[fieldName];
    if (typeof val !== "boolean") return null;
    return { ts: entry.ts, min, [valueProp]: val } as BoolPt;
  }, timeZone);

  const windows: BooleanLogWindow[] = [];
  let curRun: BoolPt[] | null = null;
  const flushRun = () => {
    if (!curRun || !curRun.length) return;
    const start = curRun[0].min;
    const end = Math.min(1440, curRun[curRun.length - 1].min + CELL_LOG_BUCKET_MIN);
    if (end > start) {
      windows.push({
        start,
        end,
        durationMinutes: end - start,
        fullRangeLabel: `${fmtMinutes(start)}–${fmtMinutes(end)}`,
        sampleCount: curRun.length
      });
    }
    curRun = null;
  };

  for (const pt of points) {
    if (!pt[valueProp]) {
      flushRun();
      continue;
    }
    if (!curRun) {
      curRun = [pt];
      continue;
    }
    const prev = curRun[curRun.length - 1];
    if (Math.abs(pt.ts - prev.ts) > MAX_TEMP_LOG_GAP_SEC || pt.min < prev.min || pt.min - prev.min > 20) {
      flushRun();
      curRun = [pt];
    } else {
      curRun.push(pt);
    }
  }
  flushRun();

  return { points, windows };
}

export function buildCellStateSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): { points: CellBypassPoint[]; bypassWindows: BooleanLogWindow[] } {
  const { points, windows } = buildBooleanLogSeries(roomTempLog, "cellBypass", "bypass", dayKey, nowMs, timeZone);
  return { points, bypassWindows: windows };
}

export function buildValloxHeatingSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): { points: ValloxHeatingPoint[]; heatingWindows: BooleanLogWindow[] } {
  const { points, windows } = buildBooleanLogSeries(roomTempLog, "valloxHeating", "heating", dayKey, nowMs, timeZone);
  return { points, heatingWindows: windows };
}

export function booleanWindowAtMinute(
  windows: readonly BooleanLogWindow[] | null | undefined,
  min: number
): BooleanLogWindow | null {
  if (!Array.isArray(windows) || !windows.length) return null;
  for (const w of windows) {
    if (min >= w.start && min < w.end) return w;
  }
  return null;
}

export function cellBypassWindowAtMinute(
  bypassWindows: readonly BooleanLogWindow[] | null | undefined,
  min: number
): BooleanLogWindow | null {
  return booleanWindowAtMinute(bypassWindows, min);
}

export function loggedBucketAtMinute<T extends TimedPoint>(
  points: readonly T[] | null | undefined,
  min: number,
  maxDistMin = 9
): T | null {
  if (!Array.isArray(points) || !points.length) return null;
  let inside: T | null = null;
  for (const pt of points) {
    if (min >= pt.min && min < Math.min(1440, pt.min + CELL_LOG_BUCKET_MIN)) {
      inside = pt;
    }
  }
  if (inside) return inside;
  let best: T | null = null;
  let bestDist = maxDistMin + 0.001;
  for (const pt of points) {
    const dist = Math.abs(pt.min - min);
    if (dist <= bestDist) {
      bestDist = dist;
      best = pt;
    }
  }
  return best;
}

export function loggedCellStateAtMinute(
  points: readonly CellBypassPoint[] | null | undefined,
  min: number,
  maxDistMin = 9
): CellBypassPoint | null {
  return loggedBucketAtMinute(points, min, maxDistMin);
}

function splitContiguousRuns<T extends TimedPoint>(points: readonly T[]): T[][] {
  const runs: T[][] = [];
  for (const pt of points) {
    if (!runs.length) {
      runs.push([pt]);
      continue;
    }
    const curRun = runs[runs.length - 1];
    const prev = curRun[curRun.length - 1];
    // Start a new run on outage gaps (>20m) or when local clock steps backward across DST fall-back
    // so SVG polylines never slash backward horizontally.
    if (Math.abs(pt.ts - prev.ts) > MAX_TEMP_LOG_GAP_SEC || pt.min < prev.min || pt.min - prev.min > 20) {
      runs.push([pt]);
    } else {
      curRun.push(pt);
    }
  }
  return runs;
}

export function buildRoomTempSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  roomId: string,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): RoomTempSeries {
  const points = collectDayLogEntries<TempPoint>(roomTempLog, dayKey, nowMs, (entry, min) => {
    const val = entry[roomId];
    if (typeof val !== "number" || Number.isNaN(val)) return null;
    return { ts: entry.ts, min, temp: val };
  }, timeZone);
  if (!points.length) {
    return { roomId, points: [], runs: [] };
  }
  return { roomId, points, runs: splitContiguousRuns(points) };
}

export function buildFanPctSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): FanPctSeries {
  const points = collectDayLogEntries<FanPctPoint>(roomTempLog, dayKey, nowMs, (entry, min) => {
    const val = entry.fanPct;
    if (typeof val !== "number" || Number.isNaN(val) || val < 0 || val > 100) return null;
    return { ts: entry.ts, min, pct: val };
  }, timeZone);
  if (!points.length) {
    return { points: [], runs: [] };
  }
  return { points, runs: splitContiguousRuns(points) };
}

export function computeFanPctDomain(
  points: readonly FanPctPoint[] | null | undefined
): { pctMin: number; pctMax: number; pctStep: number } {
  let minP = Infinity;
  let maxP = -Infinity;
  if (Array.isArray(points)) {
    for (const pt of points) {
      if (pt && typeof pt.pct === "number" && !Number.isNaN(pt.pct)) {
        if (pt.pct < minP) minP = pt.pct;
        if (pt.pct > maxP) maxP = pt.pct;
      }
    }
  }
  if (!Number.isFinite(minP) || !Number.isFinite(maxP)) {
    return { pctMin: 0, pctMax: 100, pctStep: 20 };
  }
  let pctMin = Math.max(0, Math.floor((minP - 10) / 10) * 10);
  let pctMax = Math.min(100, Math.ceil((maxP + 10) / 10) * 10);
  if (pctMax - pctMin < 20) {
    if (pctMin === 0) pctMax = Math.min(100, pctMin + 20);
    else pctMin = Math.max(0, pctMax - 20);
  }
  const span = pctMax - pctMin;
  let pctStep: number;
  if (span <= 50 || span === 70) pctStep = 10;
  else if (span === 90) pctStep = 30;
  else pctStep = 20;
  return { pctMin, pctMax, pctStep };
}

export function buildCo2Series(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): Co2Series {
  const points = collectDayLogEntries<Co2Point>(roomTempLog, dayKey, nowMs, (entry, min) => {
    const val = entry.co2Ppm;
    if (typeof val !== "number" || Number.isNaN(val) || val < 250 || val > 10000) return null;
    return { ts: entry.ts, min, ppm: val };
  }, timeZone);
  if (!points.length) {
    return { points: [], runs: [] };
  }
  return { points, runs: splitContiguousRuns(points) };
}

const CO2_AXIS_STEPS = [50, 100, 200, 250, 500, 1000, 2000];

export function computeCo2Domain(
  points: readonly Co2Point[] | null | undefined
): { co2Min: number; co2Max: number; co2Step: number } {
  let minC = Infinity;
  let maxC = -Infinity;
  if (Array.isArray(points)) {
    for (const pt of points) {
      if (pt && typeof pt.ppm === "number" && !Number.isNaN(pt.ppm)) {
        if (pt.ppm < minC) minC = pt.ppm;
        if (pt.ppm > maxC) maxC = pt.ppm;
      }
    }
  }
  if (!Number.isFinite(minC) || !Number.isFinite(maxC)) {
    return { co2Min: 400, co2Max: 1000, co2Step: 200 };
  }
  const rawSpan = maxC - minC;
  const pad = Math.max(50, rawSpan * 0.12);
  let rawMin = Math.max(0, minC - pad);
  let rawMax = maxC + pad;
  if (rawMax - rawMin < 200) {
    const extra = (200 - (rawMax - rawMin)) / 2;
    rawMin = Math.max(0, rawMin - extra);
    rawMax = Math.max(rawMin + 200, rawMax + extra);
  }

  for (const step of CO2_AXIS_STEPS) {
    const co2Min = Math.max(0, Math.floor(rawMin / step) * step);
    let co2Max = Math.ceil(rawMax / step) * step;
    if (co2Max - co2Min < step * 2) {
      co2Max = co2Min + step * 2;
    }
    if ((co2Max - co2Min) / step <= 6) {
      return { co2Min, co2Max, co2Step: step };
    }
  }
  const step = CO2_AXIS_STEPS[CO2_AXIS_STEPS.length - 1];
  const co2Min = Math.max(0, Math.floor(rawMin / step) * step);
  const co2Max = Math.max(co2Min + step * 2, Math.ceil(rawMax / step) * step);
  return { co2Min, co2Max, co2Step: step };
}

export function polylinePathFromPoints<T extends TimedPoint>(
  points: readonly T[],
  xOf: (min: number) => number,
  yOf: (val: number) => number,
  valueKey: keyof T = "temp" as keyof T
): string {
  if (!Array.isArray(points) || points.length < 2) return "";
  let d = `M ${xOf(points[0].min).toFixed(1)} ${yOf(Number(points[0][valueKey])).toFixed(1)}`;
  for (let i = 1; i < points.length; i++) {
    d += ` L ${xOf(points[i].min).toFixed(1)} ${yOf(Number(points[i][valueKey])).toFixed(1)}`;
  }
  return d;
}

export function loggedTempAtMinute<T extends TimedPoint>(
  points: readonly T[] | null | undefined,
  min: number,
  maxDistMin = 9
): T | null {
  if (!Array.isArray(points) || !points.length) return null;
  let best: T | null = null;
  let bestDist = maxDistMin + 0.001;
  for (const pt of points) {
    const dist = Math.abs(pt.min - min);
    if (dist <= bestDist) {
      bestDist = dist;
      best = pt;
    }
  }
  return best;
}

export function loggedFanPctAtMinute(
  points: readonly FanPctPoint[] | null | undefined,
  min: number,
  maxDistMin = 9
): FanPctPoint | null {
  return loggedTempAtMinute(points, min, maxDistMin);
}

export function loggedCo2AtMinute(
  points: readonly Co2Point[] | null | undefined,
  min: number,
  maxDistMin = 9
): Co2Point | null {
  return loggedTempAtMinute(points, min, maxDistMin);
}

export interface RoomTempLogPayload {
  roomTempLog?: RoomTempLogEntry[];
  sample?: RoomTempLogEntry;
  samples?: RoomTempLogEntry[];
  rev?: number;
}

/**
 * Applies either a full roomTempLog replacement ({ roomTempLog: [...] }) or an incremental
 * single/multi-bucket delta ({ sample: {...} } / { samples: [...] }) onto the existing sorted log,
 * pruning entries older than the 7-day retention window.
 */
export function applyRoomTempLogUpdate(
  existingLog: readonly RoomTempLogEntry[] | null | undefined,
  payload: RoomTempLogPayload | RoomTempLogDelta | null | undefined,
  nowMs = Date.now()
): RoomTempLogEntry[] {
  if (!payload || typeof payload !== "object") {
    return Array.isArray(existingLog) ? [...existingLog] : [];
  }
  const p = payload as RoomTempLogPayload;
  if (Array.isArray(p.roomTempLog)) {
    return p.roomTempLog;
  }
  const incoming = p.sample && typeof p.sample.ts === "number"
    ? [p.sample]
    : (Array.isArray(p.samples)
      ? p.samples.filter((s) => s && typeof s.ts === "number")
      : []);
  if (!incoming.length) {
    return Array.isArray(existingLog) ? [...existingLog] : [];
  }

  const next = Array.isArray(existingLog) ? existingLog.slice() : [];
  for (const sample of incoming) {
    const ts = sample.ts;
    const lastIdx = next.length - 1;
    if (lastIdx >= 0 && next[lastIdx].ts === ts) {
      next[lastIdx] = sample;
    } else if (lastIdx < 0 || next[lastIdx].ts < ts) {
      next.push(sample);
    } else {
      const idx = next.findIndex((e) => e.ts >= ts);
      if (idx < 0) {
        next.push(sample);
      } else if (next[idx].ts === ts) {
        next[idx] = sample;
      } else {
        next.splice(idx, 0, sample);
      }
    }
  }

  const cutoffSec = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 1000) - 600;
  let dropCount = 0;
  while (dropCount < next.length && next[dropCount].ts < cutoffSec) {
    dropCount++;
  }
  return dropCount > 0 ? next.slice(dropCount) : next;
}

/**
 * Merges roomTempLog (full array, reconnect delta array, or omitted unchanged log) and updates
 * the client's { bootId, tempRev } cursor for future SSE reconnects.
 */
export function mergeStateRoomTempLog(
  prevLog: readonly RoomTempLogEntry[] | null | undefined,
  prevCursor: RoomTempLogCursor | null,
  nextState: AppState | null | undefined,
  pendingUpdates: readonly (RoomTempLogDelta | RoomTempLogPayload)[] = [],
  nowMs = Date.now()
): { roomTempLog: RoomTempLogEntry[]; cursor: RoomTempLogCursor | null } {
  const nextBootId = typeof nextState?.server?.bootId === "string" && nextState.server.bootId
    ? nextState.server.bootId
    : null;
  const nextRev = typeof nextState?.roomTempLogRev === "number" && Number.isInteger(nextState.roomTempLogRev)
    ? nextState.roomTempLogRev
    : null;

  let log: RoomTempLogEntry[];
  let cursor: RoomTempLogCursor | null = prevCursor ? { ...prevCursor } : null;

  if (Array.isArray(nextState?.roomTempLog)) {
    log = nextState.roomTempLog;
    cursor = nextBootId && nextRev !== null ? { bootId: nextBootId, tempRev: nextRev } : null;
  } else if (Array.isArray(nextState?.roomTempLogDelta)) {
    log = applyRoomTempLogUpdate(prevLog || [], { samples: nextState.roomTempLogDelta as RoomTempLogEntry[] }, nowMs);
    if (nextBootId && nextRev !== null) {
      cursor = { bootId: nextBootId, tempRev: nextRev };
    }
  } else {
    log = Array.isArray(prevLog) ? [...prevLog] : [];
    if (nextBootId && cursor?.bootId && nextBootId !== cursor.bootId) {
      cursor = null;
    }
    if (nextBootId && nextRev !== null) {
      const sameBoot = cursor?.bootId === nextBootId;
      cursor = {
        bootId: nextBootId,
        tempRev: sameBoot && cursor ? Math.max(cursor.tempRev || 0, nextRev) : nextRev
      };
    }
  }

  for (const pending of pendingUpdates) {
    const applied = applyRoomTempLogEvent(log, cursor, pending, nowMs);
    log = applied.roomTempLog;
    cursor = applied.cursor;
  }

  return { roomTempLog: log, cursor };
}

/**
 * Applies a live SSE roomTempLog / roomTempLogDelta event and advances the cursor revision.
 */
export function applyRoomTempLogEvent(
  prevLog: readonly RoomTempLogEntry[] | null | undefined,
  prevCursor: RoomTempLogCursor | null,
  data: RoomTempLogDelta | RoomTempLogPayload | null | undefined,
  nowMs = Date.now()
): { roomTempLog: RoomTempLogEntry[]; cursor: RoomTempLogCursor | null } {
  const nextLog = applyRoomTempLogUpdate(prevLog || [], data, nowMs);
  let nextCursor = prevCursor;
  if (prevCursor?.bootId && typeof data?.rev === "number" && Number.isInteger(data.rev)) {
    const nextRev = Array.isArray((data as RoomTempLogPayload)?.roomTempLog)
      ? data.rev
      : Math.max(prevCursor.tempRev || 0, data.rev);
    nextCursor = { bootId: prevCursor.bootId, tempRev: nextRev };
  }
  return { roomTempLog: nextLog, cursor: nextCursor };
}
