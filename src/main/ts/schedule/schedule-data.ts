import { ALL_DAYS, DAY_LABELS, JS_DAY_TO_KEY, timerRunsOnDay } from "../core/dom.ts";
import { getZonedParts, instantToWallUtcMs, resolveTimeZone, shiftCalendarDate } from "../core/time.ts";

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

export interface ScheduleDayLogData {
  roomTempSeries: Map<string, RoomTempSeries>;
  cellSeries: { points: CellBypassPoint[]; bypassWindows: BooleanLogWindow[] };
  valloxHeatingSeries: { points: ValloxHeatingPoint[]; heatingWindows: BooleanLogWindow[] };
  fanPctSeries: FanPctSeries;
  co2Series: Co2Series;
  hasCellLog: boolean;
  hasValloxHeatingLog: boolean;
  hasFanPctLog: boolean;
  hasCo2Log: boolean;
}

export interface ScheduleDayLogCache {
  tz: string | null;
  dayKey: DayKey;
  todayKey: DayKey;
  roomIdsKey: string;
  win: DayEpochWindow | null;
  logRef: readonly RoomTempLogEntry[];
  buckets: DayLogBucket[];
  hasAnyCellLog: boolean;
  hasAnyValloxHeatingLog: boolean;
  hasAnyFanPctLog: boolean;
  hasAnyCo2Log: boolean;
  data: ScheduleDayLogData;
}

export interface ScheduleDayLogUpdateResult {
  cache: ScheduleDayLogCache;
  changed: boolean;
  fullRebuild: boolean;
  changedRooms: ReadonlySet<string>;
  tempChanged: boolean;
  cellChanged: boolean;
  valloxHeatingChanged: boolean;
  fanChanged: boolean;
  co2Changed: boolean;
  presenceChanged: boolean;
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
  if (prevMin != null && prevMin === curMin) {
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

interface DayLogBucket {
  entry: RoomTempLogEntry;
  ts: number;
  min: number;
}

interface DayLogScanResult {
  win: DayEpochWindow | null;
  buckets: DayLogBucket[];
  hasAnyCellLog: boolean;
  hasAnyValloxHeatingLog: boolean;
  hasAnyFanPctLog: boolean;
  hasAnyCo2Log: boolean;
}

interface DayEpochWindow {
  tz: string | null;
  target: { year: number; month: number; day: number };
  cutoffSec: number;
  constantOffset: boolean;
  dayStartMs: number;
  dayEndMs: number;
  scanMinMs: number;
  scanMaxMs: number;
}

const DAY_MS = 86_400_000;
const DST_PROBE_PAD_MS = 10_800_000; // 3 hours before/after local day bounds

function resolveDayEpochWindow(
  dayKey: DayKey,
  nowMs: number,
  timeZone?: unknown
): DayEpochWindow | null {
  const targetDayIdx = JS_DAY_TO_KEY.indexOf(dayKey);
  if (targetDayIdx < 0) {
    return null;
  }
  const tz = resolveTimeZone(timeZone);
  const safeNowMs = Math.trunc(nowMs);
  const nowParts = getZonedParts(safeNowMs, tz);
  const daysBack = (nowParts.dayOfWeek - targetDayIdx + 7) % 7;
  const target = shiftCalendarDate(nowParts.year, nowParts.month, nowParts.day, -daysBack);
  const cutoffSec = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 1000);

  const nowWallUtcMs = Date.UTC(
    nowParts.year,
    nowParts.month - 1,
    nowParts.day,
    nowParts.hour,
    nowParts.minute,
    nowParts.second,
    nowParts.millisecond
  );
  const nowOffsetMs = nowWallUtcMs - safeNowMs;
  const targetMidnightUtcMs = Date.UTC(target.year, target.month - 1, target.day, 0, 0, 0);
  const approxStartMs = targetMidnightUtcMs - nowOffsetMs;

  const probeStartMs = approxStartMs - DST_PROBE_PAD_MS;
  const probeEndMs = approxStartMs + DAY_MS + DST_PROBE_PAD_MS;
  const offsetStartMs = instantToWallUtcMs(probeStartMs, tz) - probeStartMs;
  const offsetEndMs = instantToWallUtcMs(probeEndMs, tz) - probeEndMs;

  if (offsetStartMs === offsetEndMs) {
    const dayStartMs = targetMidnightUtcMs - offsetStartMs;
    const dayEndMs = dayStartMs + DAY_MS;
    return {
      tz,
      target,
      cutoffSec,
      constantOffset: true,
      dayStartMs,
      dayEndMs,
      scanMinMs: dayStartMs,
      scanMaxMs: dayEndMs
    };
  }

  const maxOffsetMs = Math.max(offsetStartMs, offsetEndMs);
  const minOffsetMs = Math.min(offsetStartMs, offsetEndMs);
  return {
    tz,
    target,
    cutoffSec,
    constantOffset: false,
    dayStartMs: 0,
    dayEndMs: 0,
    scanMinMs: targetMidnightUtcMs - maxOffsetMs - 3_600_000,
    scanMaxMs: targetMidnightUtcMs + DAY_MS - minOffsetMs + 3_600_000
  };
}

function mapEntryToDayBucket(
  entry: RoomTempLogEntry | null | undefined,
  win: DayEpochWindow,
  cutoffSec: number
): DayLogBucket | null {
  if (!entry || typeof entry.ts !== "number" || entry.ts < cutoffSec) return null;
  const entryMs = entry.ts * 1000;
  if (win.constantOffset) {
    if (entryMs < win.dayStartMs || entryMs >= win.dayEndMs) return null;
    return { entry, ts: entry.ts, min: Math.floor((entryMs - win.dayStartMs) / 60_000) };
  }
  if (entryMs < win.scanMinMs || entryMs >= win.scanMaxMs) return null;
  const p = getZonedParts(entryMs, win.tz);
  if (p.year !== win.target.year || p.month !== win.target.month || p.day !== win.target.day) return null;
  return { entry, ts: entry.ts, min: p.hour * 60 + p.minute };
}

function scanDayLogBuckets(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs: number,
  timeZone?: unknown,
  trackPresenceFlags = false
): DayLogScanResult {
  let hasAnyCellLog = false;
  let hasAnyValloxHeatingLog = false;
  let hasAnyFanPctLog = false;
  let hasAnyCo2Log = false;

  const win = resolveDayEpochWindow(dayKey, nowMs, timeZone);

  if (!Array.isArray(roomTempLog) || !roomTempLog.length) {
    return {
      win,
      buckets: [],
      hasAnyCellLog,
      hasAnyValloxHeatingLog,
      hasAnyFanPctLog,
      hasAnyCo2Log
    };
  }

  if (!win) {
    if (trackPresenceFlags) {
      for (const entry of roomTempLog) {
        if (!hasAnyCellLog && typeof entry?.cellBypass === "boolean") hasAnyCellLog = true;
        if (!hasAnyValloxHeatingLog && typeof entry?.valloxHeating === "boolean") hasAnyValloxHeatingLog = true;
        if (!hasAnyFanPctLog && typeof entry?.fanPct === "number") hasAnyFanPctLog = true;
        if (!hasAnyCo2Log && typeof entry?.co2Ppm === "number") hasAnyCo2Log = true;
        if (hasAnyCellLog && hasAnyValloxHeatingLog && hasAnyFanPctLog && hasAnyCo2Log) break;
      }
    }
    return {
      win,
      buckets: [],
      hasAnyCellLog,
      hasAnyValloxHeatingLog,
      hasAnyFanPctLog,
      hasAnyCo2Log
    };
  }

  const buckets: DayLogBucket[] = [];
  let sorted = true;
  let prevTs = -Infinity;

  for (const entry of roomTempLog) {
    if (trackPresenceFlags) {
      if (!hasAnyCellLog && typeof entry?.cellBypass === "boolean") hasAnyCellLog = true;
      if (!hasAnyValloxHeatingLog && typeof entry?.valloxHeating === "boolean") hasAnyValloxHeatingLog = true;
      if (!hasAnyFanPctLog && typeof entry?.fanPct === "number") hasAnyFanPctLog = true;
      if (!hasAnyCo2Log && typeof entry?.co2Ppm === "number") hasAnyCo2Log = true;
    }
    const bucket = mapEntryToDayBucket(entry, win, win.cutoffSec);
    if (!bucket) continue;
    if (bucket.ts < prevTs) {
      sorted = false;
    }
    prevTs = bucket.ts;
    buckets.push(bucket);
  }

  // Sort chronologically so repeated local hours during DST fall-back remain distinct
  // instead of overwriting the first pass and falsely splitting at the hour boundary.
  if (!sorted) {
    buckets.sort((a, b) => a.ts - b.ts);
  }

  return {
    win,
    buckets,
    hasAnyCellLog,
    hasAnyValloxHeatingLog,
    hasAnyFanPctLog,
    hasAnyCo2Log
  };
}

function extractPointsFromDayBuckets<T extends TimedPoint>(
  buckets: readonly DayLogBucket[],
  extractPoint: (entry: RoomTempLogEntry, min: number) => T | null
): T[] {
  const points: T[] = [];
  for (const b of buckets) {
    const pt = extractPoint(b.entry, b.min);
    if (!pt) continue;
    const prev = points.length ? points[points.length - 1] : null;
    if (prev && (prev.ts === pt.ts || (prev.min === pt.min && Math.abs(pt.ts - prev.ts) < 1800))) {
      points[points.length - 1] = pt;
    } else {
      points.push(pt);
    }
  }
  return points;
}

function isRoomTempLogRoomKey(roomId: string): roomId is RoomTempLogRoomKey {
  return roomId === "vannituba" || roomId === "elutuba" || roomId === "magamistuba";
}

function buildBooleanSeriesFromBuckets<K extends string>(
  buckets: readonly DayLogBucket[],
  fieldName: "cellBypass" | "valloxHeating",
  valueProp: K
): { points: (TimedPoint & Record<K, boolean>)[]; windows: BooleanLogWindow[] } {
  type BoolPt = TimedPoint & Record<K, boolean>;
  const points = extractPointsFromDayBuckets<BoolPt>(buckets, (entry, min) => {
    const val = entry[fieldName];
    if (typeof val !== "boolean") return null;
    return { ts: entry.ts, min, [valueProp]: val } as BoolPt;
  });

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
  const { buckets } = scanDayLogBuckets(roomTempLog, dayKey, nowMs, timeZone);
  const { points, windows } = buildBooleanSeriesFromBuckets(buckets, "cellBypass", "bypass");
  return { points, bypassWindows: windows };
}

export function buildValloxHeatingSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): { points: ValloxHeatingPoint[]; heatingWindows: BooleanLogWindow[] } {
  const { buckets } = scanDayLogBuckets(roomTempLog, dayKey, nowMs, timeZone);
  const { points, windows } = buildBooleanSeriesFromBuckets(buckets, "valloxHeating", "heating");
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

function buildRoomTempSeriesFromBuckets(buckets: readonly DayLogBucket[], roomId: string): RoomTempSeries {
  if (!isRoomTempLogRoomKey(roomId)) {
    return { roomId, points: [], runs: [] };
  }
  const points = extractPointsFromDayBuckets<TempPoint>(buckets, (entry, min) => {
    const val = entry[roomId];
    if (typeof val !== "number" || Number.isNaN(val)) return null;
    return { ts: entry.ts, min, temp: val };
  });
  if (!points.length) {
    return { roomId, points: [], runs: [] };
  }
  return { roomId, points, runs: splitContiguousRuns(points) };
}

export function buildRoomTempSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  roomId: string,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): RoomTempSeries {
  if (!isRoomTempLogRoomKey(roomId)) {
    return { roomId, points: [], runs: [] };
  }
  const { buckets } = scanDayLogBuckets(roomTempLog, dayKey, nowMs, timeZone);
  return buildRoomTempSeriesFromBuckets(buckets, roomId);
}

function buildFanPctSeriesFromBuckets(buckets: readonly DayLogBucket[]): FanPctSeries {
  const points = extractPointsFromDayBuckets<FanPctPoint>(buckets, (entry, min) => {
    const val = entry.fanPct;
    if (typeof val !== "number" || Number.isNaN(val) || val < 0 || val > 100) return null;
    return { ts: entry.ts, min, pct: val };
  });
  if (!points.length) {
    return { points: [], runs: [] };
  }
  return { points, runs: splitContiguousRuns(points) };
}

export function buildFanPctSeries(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): FanPctSeries {
  const { buckets } = scanDayLogBuckets(roomTempLog, dayKey, nowMs, timeZone);
  return buildFanPctSeriesFromBuckets(buckets);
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

function buildCo2SeriesFromBuckets(buckets: readonly DayLogBucket[]): Co2Series {
  const points = extractPointsFromDayBuckets<Co2Point>(buckets, (entry, min) => {
    const val = entry.co2Ppm;
    if (typeof val !== "number" || Number.isNaN(val) || val < 250 || val > 10000) return null;
    return { ts: entry.ts, min, ppm: val };
  });
  if (!points.length) {
    return { points: [], runs: [] };
  }
  return { points, runs: splitContiguousRuns(points) };
}

export function buildCo2Series(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): Co2Series {
  const { buckets } = scanDayLogBuckets(roomTempLog, dayKey, nowMs, timeZone);
  return buildCo2SeriesFromBuckets(buckets);
}

interface RoomTempLogDeltaLink {
  base: readonly RoomTempLogEntry[];
  samples: readonly RoomTempLogEntry[];
  droppedCount: number;
  droppedHadCell: boolean;
  droppedHadValloxHeating: boolean;
  droppedHadFan: boolean;
  droppedHadCo2: boolean;
}

const roomTempLogDeltaLinks = new WeakMap<readonly RoomTempLogEntry[], RoomTempLogDeltaLink>();
const MAX_DELTA_CHAIN_HOPS = 32;

function linkRoomTempLogDelta(
  result: readonly RoomTempLogEntry[],
  link: RoomTempLogDeltaLink
): void {
  roomTempLogDeltaLinks.set(result, link);
}

interface CollectedDeltaChain {
  samples: RoomTempLogEntry[];
  droppedCount: number;
  droppedHadCell: boolean;
  droppedHadValloxHeating: boolean;
  droppedHadFan: boolean;
  droppedHadCo2: boolean;
}

function collectRoomTempLogDeltaChain(
  baseLog: readonly RoomTempLogEntry[],
  targetLog: readonly RoomTempLogEntry[]
): CollectedDeltaChain | null {
  if (targetLog === baseLog) {
    return {
      samples: [],
      droppedCount: 0,
      droppedHadCell: false,
      droppedHadValloxHeating: false,
      droppedHadFan: false,
      droppedHadCo2: false
    };
  }
  const links: RoomTempLogDeltaLink[] = [];
  let cur: readonly RoomTempLogEntry[] | undefined = targetLog;
  for (let hop = 0; hop < MAX_DELTA_CHAIN_HOPS; hop++) {
    const link = roomTempLogDeltaLinks.get(cur);
    if (!link) return null;
    links.push(link);
    cur = link.base;
    if (cur === baseLog) {
      const samples: RoomTempLogEntry[] = [];
      let droppedCount = 0;
      let droppedHadCell = false;
      let droppedHadValloxHeating = false;
      let droppedHadFan = false;
      let droppedHadCo2 = false;
      for (let i = links.length - 1; i >= 0; i--) {
        const l = links[i];
        for (const s of l.samples) samples.push(s);
        droppedCount += l.droppedCount;
        if (l.droppedHadCell) droppedHadCell = true;
        if (l.droppedHadValloxHeating) droppedHadValloxHeating = true;
        if (l.droppedHadFan) droppedHadFan = true;
        if (l.droppedHadCo2) droppedHadCo2 = true;
      }
      return {
        samples,
        droppedCount,
        droppedHadCell,
        droppedHadValloxHeating,
        droppedHadFan,
        droppedHadCo2
      };
    }
  }
  return null;
}

function validTempValue(entry: RoomTempLogEntry | null | undefined, roomId: RoomTempLogRoomKey): number | undefined {
  const val = entry?.[roomId];
  return typeof val === "number" && !Number.isNaN(val) ? val : undefined;
}

function validFanPctValue(entry: RoomTempLogEntry | null | undefined): number | undefined {
  const val = entry?.fanPct;
  return typeof val === "number" && !Number.isNaN(val) && val >= 0 && val <= 100 ? val : undefined;
}

function validCo2Value(entry: RoomTempLogEntry | null | undefined): number | undefined {
  const val = entry?.co2Ppm;
  return typeof val === "number" && !Number.isNaN(val) && val >= 250 && val <= 10000 ? val : undefined;
}

function validBoolValue(
  entry: RoomTempLogEntry | null | undefined,
  field: "cellBypass" | "valloxHeating"
): boolean | undefined {
  const val = entry?.[field];
  return typeof val === "boolean" ? val : undefined;
}

function upsertTailNumericSeries<T extends TimedPoint>(
  prevPoints: readonly T[],
  prevRuns: readonly T[][],
  pt: T | null
): { points: T[]; runs: T[][] } | null {
  if (!pt) return null;
  const prev = prevPoints.length ? prevPoints[prevPoints.length - 1] : null;
  if (prev && prev.ts === pt.ts && prev.min === pt.min) {
    const nextPoints = prevPoints.slice();
    nextPoints[nextPoints.length - 1] = pt;
    const nextRuns = prevRuns.slice();
    if (nextRuns.length > 0) {
      const lastRun = nextRuns[nextRuns.length - 1].slice();
      lastRun[lastRun.length - 1] = pt;
      nextRuns[nextRuns.length - 1] = lastRun;
    } else {
      nextRuns.push([pt]);
    }
    return { points: nextPoints, runs: nextRuns };
  }
  if (prev && (pt.ts <= prev.ts || (prev.min === pt.min && Math.abs(pt.ts - prev.ts) < 1800))) {
    return null;
  }
  const nextPoints = [...prevPoints, pt];
  const nextRuns = prevRuns.slice();
  if (!nextRuns.length) {
    nextRuns.push([pt]);
  } else {
    const lastRun = nextRuns[nextRuns.length - 1];
    const last = lastRun[lastRun.length - 1];
    if (Math.abs(pt.ts - last.ts) > MAX_TEMP_LOG_GAP_SEC || pt.min < last.min || pt.min - last.min > 20) {
      nextRuns.push([pt]);
    } else {
      nextRuns[nextRuns.length - 1] = [...lastRun, pt];
    }
  }
  return { points: nextPoints, runs: nextRuns };
}

function buildScheduleDayLogCache(
  roomTempLog: readonly RoomTempLogEntry[],
  roomIds: readonly string[],
  dayKey: DayKey,
  todayKey: DayKey,
  nowMs: number,
  tz: string | null
): ScheduleDayLogCache {
  const {
    win,
    buckets,
    hasAnyCellLog,
    hasAnyValloxHeatingLog,
    hasAnyFanPctLog,
    hasAnyCo2Log
  } = scanDayLogBuckets(roomTempLog, dayKey, nowMs, tz, true);

  const roomTempSeries = new Map<string, RoomTempSeries>();
  for (const roomId of roomIds) {
    if (!roomTempSeries.has(roomId)) {
      roomTempSeries.set(roomId, buildRoomTempSeriesFromBuckets(buckets, roomId));
    }
  }

  const cellRaw = buildBooleanSeriesFromBuckets(buckets, "cellBypass", "bypass");
  const valloxHeatingRaw = buildBooleanSeriesFromBuckets(buckets, "valloxHeating", "heating");
  const fanPctSeries = buildFanPctSeriesFromBuckets(buckets);
  const co2Series = buildCo2SeriesFromBuckets(buckets);

  const data: ScheduleDayLogData = {
    roomTempSeries,
    cellSeries: { points: cellRaw.points, bypassWindows: cellRaw.windows },
    valloxHeatingSeries: { points: valloxHeatingRaw.points, heatingWindows: valloxHeatingRaw.windows },
    fanPctSeries,
    co2Series,
    hasCellLog: cellRaw.points.length > 0 || hasAnyCellLog,
    hasValloxHeatingLog: valloxHeatingRaw.points.length > 0 || hasAnyValloxHeatingLog,
    hasFanPctLog: fanPctSeries.points.length > 0 || hasAnyFanPctLog,
    hasCo2Log: co2Series.points.length > 0 || hasAnyCo2Log
  };

  return {
    tz,
    dayKey,
    todayKey,
    roomIdsKey: roomIds.join("\u0000"),
    win,
    logRef: roomTempLog,
    buckets,
    hasAnyCellLog,
    hasAnyValloxHeatingLog,
    hasAnyFanPctLog,
    hasAnyCo2Log,
    data
  };
}

/**
 * Extracts all room temperature, Vallox cell bypass, Vallox heating, fan %, and CO2 series
 * for the selected day in a single pass over `roomTempLog`, avoiding redundant full-log scans
 * and timezone formatting per series.
 */
export function buildScheduleDayLogData(
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  roomIds: readonly string[],
  dayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): ScheduleDayLogData {
  const safeLog = Array.isArray(roomTempLog) ? roomTempLog : [];
  const tz = resolveTimeZone(timeZone);
  const todayKey = JS_DAY_TO_KEY[getZonedParts(nowMs, tz).dayOfWeek];
  return buildScheduleDayLogCache(safeLog, roomIds, dayKey, todayKey, nowMs, tz).data;
}

const EMPTY_CHANGED_ROOMS: ReadonlySet<string> = new Set();

/**
 * Updates a cached {@link ScheduleDayLogCache} incrementally when `roomTempLog` was produced by
 * one or more {@link applyRoomTempLogUpdate} deltas, avoiding full 7-day scans and untouched series
 * rebuilds. Falls back cleanly to a full single-pass scan whenever day, timezone, room list,
 * retention window, or snapshot identity changes.
 */
export function updateScheduleDayLogCache(
  prevCache: ScheduleDayLogCache | null,
  roomTempLog: readonly RoomTempLogEntry[] | null | undefined,
  roomIds: readonly string[],
  dayKey: DayKey,
  todayKey: DayKey,
  nowMs = Date.now(),
  timeZone?: unknown
): ScheduleDayLogUpdateResult {
  const safeLog = Array.isArray(roomTempLog) ? roomTempLog : [];
  const tz = resolveTimeZone(timeZone);
  const roomIdsKey = roomIds.join("\u0000");

  const fullRebuildResult = (): ScheduleDayLogUpdateResult => {
    const cache = buildScheduleDayLogCache(safeLog, roomIds, dayKey, todayKey, nowMs, tz);
    const changedRooms = new Set<string>(roomIds);
    return {
      cache,
      changed: true,
      fullRebuild: true,
      changedRooms,
      tempChanged: true,
      cellChanged: true,
      valloxHeatingChanged: true,
      fanChanged: true,
      co2Changed: true,
      presenceChanged: true
    };
  };

  if (
    !prevCache
    || prevCache.tz !== tz
    || prevCache.dayKey !== dayKey
    || prevCache.todayKey !== todayKey
    || prevCache.roomIdsKey !== roomIdsKey
    || !prevCache.win
  ) {
    return fullRebuildResult();
  }

  const nextCutoffSec = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 1000);
  if (prevCache.buckets.length > 0 && prevCache.buckets[0].ts < nextCutoffSec) {
    return fullRebuildResult();
  }

  const chain = collectRoomTempLogDeltaChain(prevCache.logRef, safeLog);
  if (!chain) {
    return fullRebuildResult();
  }

  if (chain.droppedCount > 0) {
    const earliestRemainingTs = safeLog.length > 0 ? safeLog[0].ts : Infinity;
    if (prevCache.buckets.length > 0 && prevCache.buckets[0].ts < earliestRemainingTs) {
      return fullRebuildResult();
    }
    const prevData = prevCache.data;
    if (
      (chain.droppedHadCell && prevData.cellSeries.points.length === 0)
      || (chain.droppedHadValloxHeating && prevData.valloxHeatingSeries.points.length === 0)
      || (chain.droppedHadFan && prevData.fanPctSeries.points.length === 0)
      || (chain.droppedHadCo2 && prevData.co2Series.points.length === 0)
    ) {
      return fullRebuildResult();
    }
  }

  if (chain.samples.length === 0) {
    const cache = prevCache.logRef === safeLog ? prevCache : { ...prevCache, logRef: safeLog };
    return {
      cache,
      changed: false,
      fullRebuild: false,
      changedRooms: EMPTY_CHANGED_ROOMS,
      tempChanged: false,
      cellChanged: false,
      valloxHeatingChanged: false,
      fanChanged: false,
      co2Changed: false,
      presenceChanged: false
    };
  }

  let hasAnyCellLog = prevCache.hasAnyCellLog;
  let hasAnyValloxHeatingLog = prevCache.hasAnyValloxHeatingLog;
  let hasAnyFanPctLog = prevCache.hasAnyFanPctLog;
  let hasAnyCo2Log = prevCache.hasAnyCo2Log;
  const mappedUpdates: DayLogBucket[] = [];

  for (const sample of chain.samples) {
    if (!hasAnyCellLog && typeof sample?.cellBypass === "boolean") hasAnyCellLog = true;
    if (!hasAnyValloxHeatingLog && typeof sample?.valloxHeating === "boolean") hasAnyValloxHeatingLog = true;
    if (!hasAnyFanPctLog && typeof sample?.fanPct === "number") hasAnyFanPctLog = true;
    if (!hasAnyCo2Log && typeof sample?.co2Ppm === "number") hasAnyCo2Log = true;
    const bucket = mapEntryToDayBucket(sample, prevCache.win, nextCutoffSec);
    if (bucket) {
      mappedUpdates.push(bucket);
    }
  }

  const prevData = prevCache.data;
  if (mappedUpdates.length === 0) {
    const nextHasCell = prevData.cellSeries.points.length > 0 || hasAnyCellLog;
    const nextHasValloxHeating = prevData.valloxHeatingSeries.points.length > 0 || hasAnyValloxHeatingLog;
    const nextHasFan = prevData.fanPctSeries.points.length > 0 || hasAnyFanPctLog;
    const nextHasCo2 = prevData.co2Series.points.length > 0 || hasAnyCo2Log;
    const presenceChanged =
      nextHasCell !== prevData.hasCellLog
      || nextHasValloxHeating !== prevData.hasValloxHeatingLog
      || nextHasFan !== prevData.hasFanPctLog
      || nextHasCo2 !== prevData.hasCo2Log;
    const nextData = presenceChanged
      ? {
        ...prevData,
        hasCellLog: nextHasCell,
        hasValloxHeatingLog: nextHasValloxHeating,
        hasFanPctLog: nextHasFan,
        hasCo2Log: nextHasCo2
      }
      : prevData;
    const cache: ScheduleDayLogCache = {
      ...prevCache,
      logRef: safeLog,
      hasAnyCellLog,
      hasAnyValloxHeatingLog,
      hasAnyFanPctLog,
      hasAnyCo2Log,
      data: nextData
    };
    return {
      cache,
      changed: presenceChanged,
      fullRebuild: false,
      changedRooms: EMPTY_CHANGED_ROOMS,
      tempChanged: false,
      cellChanged: false,
      valloxHeatingChanged: false,
      fanChanged: false,
      co2Changed: false,
      presenceChanged
    };
  }

  const buckets = prevCache.buckets.slice();
  const dirtyRooms = new Set<string>();
  let cellDirty = false;
  let valloxHeatingDirty = false;
  let fanDirty = false;
  let co2Dirty = false;
  let isTailOnly = true;

  for (const b of mappedUpdates) {
    let prevEntry: RoomTempLogEntry | null = null;
    const lastIdx = buckets.length - 1;
    if (lastIdx < 0 || b.ts > buckets[lastIdx].ts) {
      buckets.push(b);
    } else if (b.ts === buckets[lastIdx].ts) {
      prevEntry = buckets[lastIdx].entry;
      buckets[lastIdx] = b;
      if (lastIdx > 0 && buckets[lastIdx - 1].ts === b.ts) {
        isTailOnly = false;
      }
    } else {
      isTailOnly = false;
      const idx = buckets.findIndex((e) => e.ts >= b.ts);
      if (idx < 0) {
        buckets.push(b);
      } else if (buckets[idx].ts === b.ts) {
        prevEntry = buckets[idx].entry;
        buckets[idx] = b;
      } else {
        buckets.splice(idx, 0, b);
      }
    }

    for (const roomId of roomIds) {
      if (!isRoomTempLogRoomKey(roomId)) continue;
      if (validTempValue(prevEntry, roomId) !== validTempValue(b.entry, roomId)) {
        dirtyRooms.add(roomId);
      }
    }
    if (validBoolValue(prevEntry, "cellBypass") !== validBoolValue(b.entry, "cellBypass")) {
      cellDirty = true;
    }
    if (validBoolValue(prevEntry, "valloxHeating") !== validBoolValue(b.entry, "valloxHeating")) {
      valloxHeatingDirty = true;
    }
    if (validFanPctValue(prevEntry) !== validFanPctValue(b.entry)) {
      fanDirty = true;
    }
    if (validCo2Value(prevEntry) !== validCo2Value(b.entry)) {
      co2Dirty = true;
    }
  }

  const singleTailBucket = isTailOnly && mappedUpdates.length === 1 ? mappedUpdates[0] : null;

  let roomTempSeries = prevData.roomTempSeries;
  if (dirtyRooms.size > 0) {
    roomTempSeries = new Map(prevData.roomTempSeries);
    for (const roomId of dirtyRooms) {
      if (!isRoomTempLogRoomKey(roomId)) continue;
      const prevSeries = prevData.roomTempSeries.get(roomId);
      let updated: RoomTempSeries | null = null;
      if (singleTailBucket && prevSeries) {
        const val = validTempValue(singleTailBucket.entry, roomId);
        const fast = upsertTailNumericSeries(
          prevSeries.points,
          prevSeries.runs,
          val !== undefined ? { ts: singleTailBucket.ts, min: singleTailBucket.min, temp: val } : null
        );
        if (fast) {
          updated = { roomId, points: fast.points, runs: fast.runs };
        }
      }
      roomTempSeries.set(roomId, updated ?? buildRoomTempSeriesFromBuckets(buckets, roomId));
    }
  }

  let cellSeries = prevData.cellSeries;
  if (cellDirty) {
    const cellRaw = buildBooleanSeriesFromBuckets(buckets, "cellBypass", "bypass");
    cellSeries = { points: cellRaw.points, bypassWindows: cellRaw.windows };
  }

  let valloxHeatingSeries = prevData.valloxHeatingSeries;
  if (valloxHeatingDirty) {
    const heatingRaw = buildBooleanSeriesFromBuckets(buckets, "valloxHeating", "heating");
    valloxHeatingSeries = { points: heatingRaw.points, heatingWindows: heatingRaw.windows };
  }

  let fanPctSeries = prevData.fanPctSeries;
  if (fanDirty) {
    let updated: FanPctSeries | null = null;
    if (singleTailBucket) {
      const val = validFanPctValue(singleTailBucket.entry);
      const fast = upsertTailNumericSeries(
        prevData.fanPctSeries.points,
        prevData.fanPctSeries.runs,
        val !== undefined ? { ts: singleTailBucket.ts, min: singleTailBucket.min, pct: val } : null
      );
      if (fast) updated = fast;
    }
    fanPctSeries = updated ?? buildFanPctSeriesFromBuckets(buckets);
  }

  let co2Series = prevData.co2Series;
  if (co2Dirty) {
    let updated: Co2Series | null = null;
    if (singleTailBucket) {
      const val = validCo2Value(singleTailBucket.entry);
      const fast = upsertTailNumericSeries(
        prevData.co2Series.points,
        prevData.co2Series.runs,
        val !== undefined ? { ts: singleTailBucket.ts, min: singleTailBucket.min, ppm: val } : null
      );
      if (fast) updated = fast;
    }
    co2Series = updated ?? buildCo2SeriesFromBuckets(buckets);
  }

  const nextHasCell = cellSeries.points.length > 0 || hasAnyCellLog;
  const nextHasValloxHeating = valloxHeatingSeries.points.length > 0 || hasAnyValloxHeatingLog;
  const nextHasFan = fanPctSeries.points.length > 0 || hasAnyFanPctLog;
  const nextHasCo2 = co2Series.points.length > 0 || hasAnyCo2Log;
  const presenceChanged =
    nextHasCell !== prevData.hasCellLog
    || nextHasValloxHeating !== prevData.hasValloxHeatingLog
    || nextHasFan !== prevData.hasFanPctLog
    || nextHasCo2 !== prevData.hasCo2Log;

  const tempChanged = dirtyRooms.size > 0;
  const anyChanged =
    tempChanged || cellDirty || valloxHeatingDirty || fanDirty || co2Dirty || presenceChanged;

  const nextData: ScheduleDayLogData = anyChanged
    ? {
      roomTempSeries,
      cellSeries,
      valloxHeatingSeries,
      fanPctSeries,
      co2Series,
      hasCellLog: nextHasCell,
      hasValloxHeatingLog: nextHasValloxHeating,
      hasFanPctLog: nextHasFan,
      hasCo2Log: nextHasCo2
    }
    : prevData;

  const cache: ScheduleDayLogCache = {
    ...prevCache,
    logRef: safeLog,
    buckets,
    hasAnyCellLog,
    hasAnyValloxHeatingLog,
    hasAnyFanPctLog,
    hasAnyCo2Log,
    data: nextData
  };

  return {
    cache,
    changed: anyChanged,
    fullRebuild: false,
    changedRooms: dirtyRooms,
    tempChanged,
    cellChanged: cellDirty,
    valloxHeatingChanged: valloxHeatingDirty,
    fanChanged: fanDirty,
    co2Changed: co2Dirty,
    presenceChanged
  };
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

/**
 * Applies either a full roomTempLog replacement ({ roomTempLog: [...] }) or an incremental
 * single/multi-bucket delta ({ sample: {...} } / { samples: [...] }) onto the existing sorted log,
 * pruning entries older than the 7-day retention window.
 */
export function applyRoomTempLogUpdate(
  existingLog: readonly RoomTempLogEntry[] | null | undefined,
  payload: RoomTempLogEvent | null | undefined,
  nowMs = Date.now()
): RoomTempLogEntry[] {
  const emptyCopy = (): RoomTempLogEntry[] => {
    const out = Array.isArray(existingLog) ? [...existingLog] : [];
    if (Array.isArray(existingLog)) {
      linkRoomTempLogDelta(out, {
        base: existingLog,
        samples: [],
        droppedCount: 0,
        droppedHadCell: false,
        droppedHadValloxHeating: false,
        droppedHadFan: false,
        droppedHadCo2: false
      });
    }
    return out;
  };
  if (!payload || typeof payload !== "object") {
    return emptyCopy();
  }
  if ("roomTempLog" in payload && Array.isArray(payload.roomTempLog)) {
    return payload.roomTempLog;
  }
  const incoming = "sample" in payload && payload.sample && typeof payload.sample.ts === "number"
    ? [payload.sample]
    : ("samples" in payload && Array.isArray(payload.samples)
      ? payload.samples.filter((s) => s && typeof s.ts === "number")
      : []);
  if (!incoming.length) {
    return emptyCopy();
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
  let droppedHadCell = false;
  let droppedHadValloxHeating = false;
  let droppedHadFan = false;
  let droppedHadCo2 = false;
  while (dropCount < next.length && next[dropCount].ts < cutoffSec) {
    const d = next[dropCount];
    if (!droppedHadCell && typeof d?.cellBypass === "boolean") droppedHadCell = true;
    if (!droppedHadValloxHeating && typeof d?.valloxHeating === "boolean") droppedHadValloxHeating = true;
    if (!droppedHadFan && typeof d?.fanPct === "number") droppedHadFan = true;
    if (!droppedHadCo2 && typeof d?.co2Ppm === "number") droppedHadCo2 = true;
    dropCount++;
  }
  const result = dropCount > 0 ? next.slice(dropCount) : next;
  if (Array.isArray(existingLog)) {
    linkRoomTempLogDelta(result, {
      base: existingLog,
      samples: incoming,
      droppedCount: dropCount,
      droppedHadCell,
      droppedHadValloxHeating,
      droppedHadFan,
      droppedHadCo2
    });
  }
  return result;
}

/**
 * Merges roomTempLog (full array, reconnect delta array, or omitted unchanged log) and updates
 * the client's { bootId, tempRev } cursor for future SSE reconnects.
 */
export function mergeStateRoomTempLog(
  prevLog: readonly RoomTempLogEntry[] | null | undefined,
  prevCursor: RoomTempLogCursor | null,
  nextState: AppState | null | undefined,
  pendingUpdates: readonly RoomTempLogEvent[] = [],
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
    log = applyRoomTempLogUpdate(prevLog || [], { samples: nextState.roomTempLogDelta }, nowMs);
    if (nextBootId && nextRev !== null) {
      cursor = { bootId: nextBootId, tempRev: nextRev };
    }
  } else {
    log = Array.isArray(prevLog) ? [...prevLog] : [];
    if (Array.isArray(prevLog)) {
      linkRoomTempLogDelta(log, {
        base: prevLog,
        samples: [],
        droppedCount: 0,
        droppedHadCell: false,
        droppedHadValloxHeating: false,
        droppedHadFan: false,
        droppedHadCo2: false
      });
    }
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
  data: RoomTempLogEvent | null | undefined,
  nowMs = Date.now()
): { roomTempLog: RoomTempLogEntry[]; cursor: RoomTempLogCursor | null } {
  const nextLog = applyRoomTempLogUpdate(prevLog || [], data, nowMs);
  let nextCursor = prevCursor;
  if (prevCursor?.bootId && typeof data?.rev === "number" && Number.isInteger(data.rev)) {
    const nextRev = "roomTempLog" in data && Array.isArray(data.roomTempLog)
      ? data.rev
      : Math.max(prevCursor.tempRev || 0, data.rev);
    nextCursor = { bootId: prevCursor.bootId, tempRev: nextRev };
  }
  return { roomTempLog: nextLog, cursor: nextCursor };
}
