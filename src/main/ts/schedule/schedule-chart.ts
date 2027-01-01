import { $, ALL_DAYS, buildRoomColorMap, DAY_LABELS, escapeHtml, JS_DAY_TO_KEY, resolveRoomColor } from "../core/dom.ts";
import { getZonedParts, resolveTimeZone, zonedDayKey } from "../core/time.ts";
import {
  buildRoomSchedule,
  buildValloxTempSchedule,
  CO2_PPM_ID,
  co2PpmToY,
  collectHiddenLegendIds,
  computeCo2Domain,
  computeFanPctDomain,
  FAN_PCT_ID,
  fanPctToY,
  resolveFinetuneControlCutoff,
  resolveLegendHidden,
  resolveScheduleDay,
  shouldRecomputeScheduleForTimeChange,
  updateScheduleDayLogCache,
  VALLOX_TARGET_ID,
  type BooleanLogWindow,
  type CellBypassPoint,
  type Co2Point,
  type FanPctPoint,
  type FinetuneControlCutoff,
  type ScheduleDayLogCache,
  type ValloxHeatingPoint
} from "./schedule-data.ts";
import {
  ACTUAL_COOLING_COLOR,
  CO2_PPM_COLOR,
  FAN_PCT_COLOR,
  renderBandsLayerSvg,
  renderCo2LayerSvg,
  renderDefsSvg,
  renderFanLayerSvg,
  renderGridLinesSvg,
  renderNowMarkerSvg,
  renderReadingsLayerSvg,
  renderSchedulesAndCutoffsSvg,
  VALLOX_HEATING_COLOR,
  VALLOX_TARGET_COLOR,
  type ScheduleScale,
  type ScheduleSeriesItem
} from "./schedule-svg.ts";
import { createScheduleHoverController, type ScheduleHoverController } from "./schedule-tooltip.ts";

const ACTUAL_TEMPS_ID = "actual-temps";
const ACTUAL_COOLING_ID = "actual-cooling";
const VALLOX_HEATING_ID = "vallox-heating";

let lastObservedTodayKey: DayKey = zonedDayKey();
let selectedScheduleDay: DayKey = lastObservedTodayKey;
const legendHiddenOverrides = new Map<string, boolean>();
let lastFrameSig: string | null = null;
let lastScheduleSig: string | null = null;
let lastNowSig: string | null = null;
let lastLegendSig: string | null = null;
let lastDefsRoomIdsSig: string | null = null;
let lastIsEmpty: boolean | null = null;
let lastHasDayTempPoints: boolean | null = null;
let lastHasAnyLogEntries: boolean | null = null;
let lastRenderedCurMin: number | null = null;
let lastRoomsRef: readonly RoomState[] | null = null;
let lastRoomsSig = "";
let lastRoomIds: string[] = [];
let lastTimersRef: readonly WeeklyTimer[] | null = null;
let lastTimersSig = "";
let lastValloxTimersRef: readonly WeeklyTimer[] | null = null;
let lastValloxTimersSig = "";
let dayLogCache: ScheduleDayLogCache | null = null;
let scheduleSeriesCache: ScheduleSeriesItem[] = [];
let scheduleActualCoolingCache: BooleanLogWindow[] = [];
let scheduleCellPointsCache: CellBypassPoint[] = [];
let scheduleValloxHeatingCache: BooleanLogWindow[] = [];
let scheduleValloxHeatingPointsCache: ValloxHeatingPoint[] = [];
let scheduleFanPctPointsCache: FanPctPoint[] = [];
let scheduleCo2PointsCache: Co2Point[] = [];
let scheduleScaleCache: ScheduleScale | null = null;
let hoverController: ScheduleHoverController | null = null;
let getStateRef: () => AppState | null = () => null;

export function invalidateScheduleChart(): void {
  lastFrameSig = null;
  lastScheduleSig = null;
  lastNowSig = null;
  lastLegendSig = null;
  lastDefsRoomIdsSig = null;
  lastIsEmpty = null;
  lastHasDayTempPoints = null;
  lastHasAnyLogEntries = null;
  lastRenderedCurMin = null;
  lastRoomsRef = null;
  lastTimersRef = null;
  lastValloxTimersRef = null;
  dayLogCache = null;
  scheduleScaleCache = null;
}

function getMemoizedRoomsSig(rooms: readonly RoomState[]): { sig: string; roomIds: string[] } {
  if (rooms === lastRoomsRef) {
    return { sig: lastRoomsSig, roomIds: lastRoomIds };
  }
  lastRoomsRef = rooms;
  lastRoomIds = rooms.map((r) => r.id);
  lastRoomsSig = JSON.stringify(rooms.map((r) => [r.id, r.name, r.setpoint]));
  return { sig: lastRoomsSig, roomIds: lastRoomIds };
}

function getMemoizedTimersSig(timers: readonly WeeklyTimer[]): string {
  if (timers === lastTimersRef) {
    return lastTimersSig;
  }
  lastTimersRef = timers;
  lastTimersSig = JSON.stringify(
    timers
      .filter((t) => t.dpt === "9.001")
      .map((t) => [t.id, t.enabled, t.roomId, t.targetValue, t.hour, t.minute, t.second, t.daysOfWeek, t.description])
  );
  return lastTimersSig;
}

function getMemoizedValloxTimersSig(valloxTempTimers: readonly WeeklyTimer[]): string {
  if (valloxTempTimers === lastValloxTimersRef) {
    return lastValloxTimersSig;
  }
  lastValloxTimersRef = valloxTempTimers;
  lastValloxTimersSig = JSON.stringify(
    valloxTempTimers.map((t) => [t.id, t.enabled, t.targetTempC, t.hour, t.minute, t.daysOfWeek, t.description])
  );
  return lastValloxTimersSig;
}

function serializeFinetuneCutoff(cutoff: FinetuneControlCutoff | null): string {
  if (!cutoff) return "";
  return `${cutoff.min}|${cutoff.scheduledMin}|${cutoff.triggered ? 1 : 0}|${cutoff.isSkip ? 1 : 0}|${cutoff.scheduledEndMin ?? ""}|${cutoff.savedMinutes ?? ""}`;
}

function isScaleEquivalent(prev: ScheduleScale | null, next: ScheduleScale): boolean {
  if (!prev) return false;
  if (
    prev.W !== next.W
    || prev.H !== next.H
    || prev.padL !== next.padL
    || prev.padR !== next.padR
    || prev.showTempAxis !== next.showTempAxis
    || prev.showFanAxis !== next.showFanAxis
    || prev.showCo2Axis !== next.showCo2Axis
  ) {
    return false;
  }
  if (next.showTempAxis && (prev.yMin !== next.yMin || prev.yMax !== next.yMax)) {
    return false;
  }
  if (next.showFanAxis && (prev.pctMin !== next.pctMin || prev.pctMax !== next.pctMax || prev.pctStep !== next.pctStep)) {
    return false;
  }
  if (next.showCo2Axis && (prev.co2Min !== next.co2Min || prev.co2Max !== next.co2Max || prev.co2Step !== next.co2Step)) {
    return false;
  }
  return true;
}

export function renderScheduleChartFromState(st: AppState | null | undefined): void {
  if (!st) return;
  renderScheduleChart(
    st.rooms || [],
    st.timers || [],
    st.valloxTempTimers || [],
    st.connections?.vallox || null,
    st.roomTempLog || [],
    st.server?.timeZone,
    st.apartment?.heatingFinetune || null
  );
}

function rerenderFromState(): void {
  renderScheduleChartFromState(getStateRef());
}

function getVisibleSeries(series: readonly ScheduleSeriesItem[], actualHidden: boolean): ScheduleSeriesItem[] {
  return series.filter((s) =>
    !s.hidden && (s.effectiveSegments.length > 0 || (!actualHidden && (s.tempSeries?.points?.length || 0) > 0))
  );
}

function computeYDomain(visibleSeries: readonly ScheduleSeriesItem[], actualHidden: boolean): { yMin: number; yMax: number } {
  let minT = Infinity;
  let maxT = -Infinity;
  for (const s of visibleSeries) {
    for (const seg of [...s.scheduledSegments, ...s.effectiveSegments]) {
      if (seg.temp < minT) minT = seg.temp;
      if (seg.temp > maxT) maxT = seg.temp;
    }
    if (!actualHidden && s.tempSeries?.points) {
      for (const pt of s.tempSeries.points) {
        if (pt.temp < minT) minT = pt.temp;
        if (pt.temp > maxT) maxT = pt.temp;
      }
    }
  }
  if (!Number.isFinite(minT) || !Number.isFinite(maxT)) {
    minT = 18;
    maxT = 25;
  }
  const yMin = Math.min(33, Math.max(4, Math.floor(minT - 1)));
  const yMax = Math.min(35, Math.max(yMin + 2, Math.ceil(maxT + 1)));
  return { yMin, yMax };
}

function renderDayPills(today: DayKey): void {
  const wrap = $("schedule-day-pills");
  if (!wrap) return;
  let buttons = wrap.querySelectorAll<HTMLButtonElement>("[data-sched-day]");
  if (buttons.length !== ALL_DAYS.length) {
    wrap.innerHTML = ALL_DAYS.map((d) =>
      `<button type="button" class="schedule-day-btn" data-sched-day="${d}"></button>`
    ).join("");
    buttons = wrap.querySelectorAll<HTMLButtonElement>("[data-sched-day]");
    buttons.forEach((btn) => {
      const day = btn.dataset.schedDay as DayKey | undefined;
      if (!day) return;
      btn.textContent = DAY_LABELS[day];
      btn.addEventListener("click", () => {
        selectedScheduleDay = day;
        lastFrameSig = null;
        lastNowSig = null;
        rerenderFromState();
      });
    });
  }
  buttons.forEach((btn) => {
    const d = btn.dataset.schedDay as DayKey | undefined;
    if (!d) return;
    btn.classList.toggle("active", d === selectedScheduleDay);
    btn.classList.toggle("is-today", d === today);
    btn.title = d === today ? `${DAY_LABELS[d]} (Today)` : DAY_LABELS[d];
  });
}

interface LegendChipOptions {
  toggleId: string;
  label: string;
  hidden: boolean;
  swatchColor?: string | null;
  dotted?: boolean;
  striped?: string | null;
  dashed?: boolean;
  solidLine?: boolean;
}

function createLegendChip({
  toggleId,
  label,
  hidden,
  swatchColor = null,
  dotted = false,
  striped = null,
  dashed = false,
  solidLine = false
}: LegendChipOptions): HTMLButtonElement {
  const btn = document.createElement("button");
  btn.type = "button";
  btn.dataset.legendId = toggleId;
  btn.className = "legend-chip" + (hidden ? " off" : "");
  let iconHtml: string;
  if (dotted) {
    iconHtml = `<span class="legend-dots"></span>`;
  } else if (dashed) {
    iconHtml = `<span class="legend-swatch-fan"></span>`;
  } else if (solidLine) {
    iconHtml = `<span class="legend-swatch-co2"></span>`;
  } else if (striped === "red") {
    iconHtml = `<span class="legend-swatch-striped-red"></span>`;
  } else if (striped) {
    iconHtml = `<span class="legend-swatch-striped"></span>`;
  } else {
    iconHtml = `<span class="legend-swatch" style="background:${swatchColor}"></span>`;
  }
  btn.innerHTML = `
    ${iconHtml}
    <span>${escapeHtml(label)}</span>
  `;
  btn.addEventListener("click", () => {
    const currentlyHidden = btn.classList.contains("off");
    legendHiddenOverrides.set(toggleId, !currentlyHidden);
    lastFrameSig = null;
    lastNowSig = null;
    rerenderFromState();
  });
  return btn;
}

interface RenderLegendOptions {
  legendEl: HTMLElement;
  series: readonly ScheduleSeriesItem[];
  actualHidden: boolean;
  roomTempLog: readonly RoomTempLogEntry[];
  totalDayTempPoints: number;
  hasCellLog: boolean;
  actualCoolingHidden: boolean;
  hasValloxHeatingLog: boolean;
  valloxHeatingHidden: boolean;
  hasFanPctLog: boolean;
  fanPctHidden: boolean;
  hasCo2Log: boolean;
  co2Hidden: boolean;
}

function renderLegend({
  legendEl,
  series,
  actualHidden,
  roomTempLog,
  totalDayTempPoints,
  hasCellLog,
  actualCoolingHidden,
  hasValloxHeatingLog,
  valloxHeatingHidden,
  hasFanPctLog,
  fanPctHidden,
  hasCo2Log,
  co2Hidden
}: RenderLegendOptions): void {
  const items: LegendChipOptions[] = series.map((s) => ({
    toggleId: s.room.id,
    label: s.room.name,
    hidden: s.hidden,
    swatchColor: s.color
  }));
  if ((roomTempLog && roomTempLog.length > 0) || totalDayTempPoints > 0) {
    items.push({ toggleId: ACTUAL_TEMPS_ID, label: "Readings", hidden: actualHidden, dotted: true });
  }
  if (hasCellLog) {
    items.push({ toggleId: ACTUAL_COOLING_ID, label: "Cell Bypass", hidden: actualCoolingHidden, swatchColor: ACTUAL_COOLING_COLOR, striped: "blue" });
  }
  if (hasValloxHeatingLog) {
    items.push({ toggleId: VALLOX_HEATING_ID, label: "Vallox Heating", hidden: valloxHeatingHidden, swatchColor: VALLOX_HEATING_COLOR, striped: "red" });
  }
  if (hasFanPctLog) {
    items.push({ toggleId: FAN_PCT_ID, label: "Fan %", hidden: fanPctHidden, swatchColor: FAN_PCT_COLOR, dashed: true });
  }
  if (hasCo2Log) {
    items.push({ toggleId: CO2_PPM_ID, label: "CO₂", hidden: co2Hidden, swatchColor: CO2_PPM_COLOR, solidLine: true });
  }

  const structSig = items
    .map((i) => `${i.toggleId}:${i.label}:${i.swatchColor || ""}:${i.dotted ? 1 : 0}:${i.striped || ""}:${i.dashed ? 1 : 0}:${i.solidLine ? 1 : 0}`)
    .join("|");
  if (structSig === lastLegendSig) {
    for (const item of items) {
      const btn = [...legendEl.children].find((el) => (el as HTMLElement).dataset.legendId === item.toggleId);
      if (btn) btn.classList.toggle("off", item.hidden);
    }
    return;
  }
  lastLegendSig = structSig;
  legendEl.innerHTML = "";
  for (const item of items) {
    legendEl.appendChild(createLegendChip(item));
  }
}

export function renderScheduleChart(
  rooms: readonly RoomState[],
  timers: readonly WeeklyTimer[],
  valloxTempTimers: readonly WeeklyTimer[] = [],
  valloxInfo: ValloxState | null = null,
  roomTempLog: readonly RoomTempLogEntry[] = [],
  timeZone?: unknown,
  heatingFinetune: HeatingFinetuneState | null = null
): void {
  const svg = $("schedule-chart");
  const wrap = $("schedule-chart-wrap");
  const legendEl = $("schedule-legend");
  if (!svg || !wrap || !legendEl) return;
  if (wrap.clientWidth === 0) return;

  const W = Math.max(320, Math.round(wrap.clientWidth));
  const H = Math.max(200, Math.round(wrap.clientHeight || 260));
  const nowMs = Date.now();
  const tz = resolveTimeZone(timeZone);
  const nowParts = getZonedParts(nowMs, tz);
  const today = JS_DAY_TO_KEY[nowParts.dayOfWeek];
  const dayState = resolveScheduleDay(selectedScheduleDay, lastObservedTodayKey, today);
  selectedScheduleDay = dayState.selectedDay;
  lastObservedTodayKey = dayState.lastTodayKey;
  const isToday = selectedScheduleDay === today;
  const curMin = nowParts.hour * 60 + nowParts.minute;

  const roomList = rooms || [];
  const timerList = timers || [];
  const valloxTimerList = valloxTempTimers || [];
  const { sig: roomsSig, roomIds } = getMemoizedRoomsSig(roomList);
  const timersSig = getMemoizedTimersSig(timerList);
  const valloxTimersSig = getMemoizedValloxTimersSig(valloxTimerList);
  const resolvedHidden = collectHiddenLegendIds(roomList, legendHiddenOverrides, valloxTimerList, heatingFinetune);
  const finetuneCutoff = resolveFinetuneControlCutoff(heatingFinetune, isToday, nowMs, tz);

  const frameSig = `${W}|${H}|${tz || "local"}|${selectedScheduleDay}|${today}|${resolvedHidden.join(",")}`;
  const scheduleSig = `${roomsSig}|${timersSig}|${valloxTimersSig}|${valloxInfo?.homeTargetTempC ?? ""}|${valloxInfo?.awayTargetTempC ?? ""}|${valloxInfo?.targetTempC ?? ""}|${serializeFinetuneCutoff(finetuneCutoff)}`;
  const nowSig = isToday ? `${selectedScheduleDay}:${curMin}` : "not-today";

  const logUpdate = updateScheduleDayLogCache(
    dayLogCache, roomTempLog, roomIds, selectedScheduleDay, today, nowMs, tz
  );
  dayLogCache = logUpdate.cache;
  const dayLogData = dayLogCache.data;

  const frameChanged = frameSig !== lastFrameSig;
  const scheduleChanged = scheduleSig !== lastScheduleSig;
  const nowChanged = nowSig !== lastNowSig;
  const hasAnyLogEntries = (roomTempLog?.length || 0) > 0;
  const anyLogPresenceChanged = hasAnyLogEntries !== lastHasAnyLogEntries;
  const actualHidden = resolveLegendHidden(ACTUAL_TEMPS_ID, roomList, legendHiddenOverrides);
  const scheduleTimeChanged = shouldRecomputeScheduleForTimeChange(
    scheduleSeriesCache, isToday, lastRenderedCurMin, curMin
  );

  if (!frameChanged && !scheduleChanged && !logUpdate.changed && !anyLogPresenceChanged && !scheduleTimeChanged) {
    if (!nowChanged) return;
    lastNowSig = nowSig;
    lastRenderedCurMin = curMin;
    const nowLayer = svg.querySelector("#chart-now-layer");
    if (nowLayer && scheduleScaleCache) {
      const visible = getVisibleSeries(scheduleSeriesCache, actualHidden);
      nowLayer.innerHTML = renderNowMarkerSvg(scheduleScaleCache, visible, isToday, curMin);
      hoverController?.refreshHover();
      return;
    }
  }

  const prevScale = scheduleScaleCache;
  if (frameChanged) {
    renderDayPills(today);
  }

  const needsSeriesRebuild =
    frameChanged || scheduleChanged || scheduleTimeChanged || logUpdate.fullRebuild || !scheduleSeriesCache.length;

  let series: ScheduleSeriesItem[];
  if (needsSeriesRebuild) {
    const roomColorMap = buildRoomColorMap(roomList);
    series = roomList.map((room, idx) => {
      const color = resolveRoomColor(room.id, roomColorMap, idx).color;
      const built = buildRoomSchedule(room, timerList, selectedScheduleDay, isToday, curMin);
      const tempSeries = dayLogData.roomTempSeries.get(room.id) || { roomId: room.id, points: [], runs: [] };
      return {
        ...built,
        tempSeries,
        color,
        hidden: resolveLegendHidden(room.id, roomList, legendHiddenOverrides, valloxTimerList, heatingFinetune),
        finetuneCutoff: room.id === "elutuba" ? finetuneCutoff : null
      };
    });

    const valloxBuilt = buildValloxTempSchedule(valloxInfo, valloxTimerList, selectedScheduleDay, isToday, curMin);
    if (valloxBuilt.effectiveSegments.length > 0 || valloxBuilt.timerCount > 0) {
      series.push({
        ...valloxBuilt,
        tempSeries: { roomId: VALLOX_TARGET_ID, points: [], runs: [] },
        color: VALLOX_TARGET_COLOR,
        hidden: resolveLegendHidden(VALLOX_TARGET_ID, roomList, legendHiddenOverrides, valloxTimerList)
      });
    }
    scheduleSeriesCache = series;
  } else {
    series = scheduleSeriesCache;
    if (logUpdate.tempChanged) {
      for (const s of series) {
        if (logUpdate.changedRooms.has(s.room.id)) {
          s.tempSeries = dayLogData.roomTempSeries.get(s.room.id) || { roomId: s.room.id, points: [], runs: [] };
        }
      }
    }
  }

  const { cellSeries, valloxHeatingSeries, fanPctSeries, co2Series } = dayLogData;
  const actualBypassWindows = cellSeries.bypassWindows;
  const actualCoolingHidden = resolveLegendHidden(ACTUAL_COOLING_ID, roomList, legendHiddenOverrides);
  const hasCellLog = dayLogData.hasCellLog;
  scheduleActualCoolingCache = actualCoolingHidden ? [] : actualBypassWindows;
  scheduleCellPointsCache = actualCoolingHidden ? [] : cellSeries.points;

  const valloxHeatingWindows = valloxHeatingSeries.heatingWindows;
  const valloxHeatingHidden = resolveLegendHidden(VALLOX_HEATING_ID, roomList, legendHiddenOverrides);
  const hasValloxHeatingLog = dayLogData.hasValloxHeatingLog;
  scheduleValloxHeatingCache = valloxHeatingHidden ? [] : valloxHeatingWindows;
  scheduleValloxHeatingPointsCache = valloxHeatingHidden ? [] : valloxHeatingSeries.points;

  const fanPctHidden = resolveLegendHidden(FAN_PCT_ID, roomList, legendHiddenOverrides);
  const hasFanPctLog = dayLogData.hasFanPctLog;
  scheduleFanPctPointsCache = fanPctHidden ? [] : fanPctSeries.points;

  const co2Hidden = resolveLegendHidden(CO2_PPM_ID, roomList, legendHiddenOverrides);
  const hasCo2Log = dayLogData.hasCo2Log;
  scheduleCo2PointsCache = co2Hidden ? [] : co2Series.points;

  const totalDayTempPoints = series.reduce((sum, s) => sum + (s.tempSeries?.points?.length || 0), 0);
  const hasDayTempPoints = totalDayTempPoints > 0;
  if (
    frameChanged
    || scheduleChanged
    || logUpdate.presenceChanged
    || anyLogPresenceChanged
    || logUpdate.fullRebuild
    || hasDayTempPoints !== lastHasDayTempPoints
  ) {
    renderLegend({
      legendEl,
      series,
      actualHidden,
      roomTempLog,
      totalDayTempPoints,
      hasCellLog,
      actualCoolingHidden,
      hasValloxHeatingLog,
      valloxHeatingHidden,
      hasFanPctLog,
      fanPctHidden,
      hasCo2Log,
      co2Hidden
    });
    lastHasDayTempPoints = hasDayTempPoints;
    lastHasAnyLogEntries = hasAnyLogEntries;
  }

  const visibleSeries = getVisibleSeries(series, actualHidden);
  const showTempAxis = series.some((s) => !s.hidden);
  const showFanAxis = hasFanPctLog && !fanPctHidden;
  const showCo2Axis = hasCo2Log && !co2Hidden;
  const sidePad = 6;
  const fanAxisW = 32;
  const co2AxisW = 32;
  const padL = showTempAxis ? 26 : sidePad;
  const padR = (showFanAxis ? fanAxisW : 0) + (showCo2Axis ? co2AxisW : 0) || sidePad;
  const padT = 20;
  const padB = 26;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const plotRight = W - padR;
  const fanAxisX = plotRight;
  const co2AxisX = showFanAxis ? plotRight + fanAxisW : plotRight;
  const { yMin, yMax } = computeYDomain(visibleSeries, actualHidden);
  const { pctMin, pctMax, pctStep } = computeFanPctDomain(fanPctSeries.points);
  const { co2Min, co2Max, co2Step } = computeCo2Domain(co2Series.points);
  const xOf = (min: number) => padL + (min / 1440) * plotW;
  const yOf = (temp: number) => padT + ((yMax - temp) / (yMax - yMin)) * plotH;
  const yOfPct = (pct: number) => fanPctToY(pct, padT, plotH, pctMin, pctMax);
  const yOfCo2 = (ppm: number) => co2PpmToY(ppm, padT, plotH, co2Min, co2Max);
  const nextScale: ScheduleScale = {
    W, H, padL, padR, padT, padB, plotW, plotH,
    showTempAxis, yMin, yMax, xOf, yOf,
    showFanAxis, fanAxisX, pctMin, pctMax, pctStep, yOfPct,
    showCo2Axis, co2AxisX, co2Min, co2Max, co2Step, yOfCo2
  };
  scheduleScaleCache = nextScale;

  const hasVisibleFan = !fanPctHidden && (fanPctSeries?.runs?.length || 0) > 0;
  const hasVisibleCo2 = !co2Hidden && (co2Series?.runs?.length || 0) > 0;
  const hasVisibleOverlays = (!actualCoolingHidden && actualBypassWindows.length > 0)
    || (!valloxHeatingHidden && valloxHeatingWindows.length > 0)
    || hasVisibleFan
    || hasVisibleCo2;
  const isEmpty = !visibleSeries.length && !hasVisibleOverlays;
  const defsRoomIdsSig = series.map((s) => `${s.room.id}:${s.color}`).join("|");

  const canPatchLayers =
    !frameChanged
    && !logUpdate.fullRebuild
    && !logUpdate.presenceChanged
    && isScaleEquivalent(prevScale, nextScale)
    && isEmpty === lastIsEmpty
    && defsRoomIdsSig === lastDefsRoomIdsSig;

  lastFrameSig = frameSig;
  lastScheduleSig = scheduleSig;
  lastNowSig = nowSig;
  lastRenderedCurMin = curMin;
  lastIsEmpty = isEmpty;
  lastDefsRoomIdsSig = defsRoomIdsSig;

  if (canPatchLayers) {
    const bandsLayer = svg.querySelector("#chart-bands-layer");
    const schedulesLayer = svg.querySelector("#chart-schedules-layer");
    const readingsLayer = svg.querySelector("#chart-readings-layer");
    const fanLayer = svg.querySelector("#chart-fan-layer");
    const co2Layer = svg.querySelector("#chart-co2-layer");
    const cutoffLayer = svg.querySelector("#chart-cutoff-layer");
    const nowLayer = svg.querySelector("#chart-now-layer");

    if (bandsLayer && schedulesLayer && readingsLayer && fanLayer && co2Layer && cutoffLayer && nowLayer) {
      let anyVisibleLayerChanged = false;
      if ((logUpdate.cellChanged && !actualCoolingHidden) || (logUpdate.valloxHeatingChanged && !valloxHeatingHidden)) {
        bandsLayer.innerHTML = renderBandsLayerSvg({
          scale: nextScale,
          actualBypassWindows,
          actualCoolingHidden,
          valloxHeatingWindows,
          valloxHeatingHidden
        });
        anyVisibleLayerChanged = true;
      }
      if (scheduleChanged || scheduleTimeChanged) {
        const { schedulesHtml, cutoffsHtml } = renderSchedulesAndCutoffsSvg(nextScale, visibleSeries, isEmpty);
        schedulesLayer.innerHTML = schedulesHtml;
        cutoffLayer.innerHTML = cutoffsHtml;
        anyVisibleLayerChanged = true;
      }
      const visibleRoomTempChanged =
        logUpdate.tempChanged && visibleSeries.some((s) => logUpdate.changedRooms.has(s.room.id));
      if (!actualHidden && (scheduleChanged || visibleRoomTempChanged)) {
        readingsLayer.innerHTML = renderReadingsLayerSvg(nextScale, visibleSeries, actualHidden);
        anyVisibleLayerChanged = true;
      }
      if (!fanPctHidden && logUpdate.fanChanged) {
        fanLayer.innerHTML = renderFanLayerSvg(nextScale, fanPctSeries, fanPctHidden);
        anyVisibleLayerChanged = true;
      }
      if (!co2Hidden && logUpdate.co2Changed) {
        co2Layer.innerHTML = renderCo2LayerSvg(nextScale, co2Series, co2Hidden);
        anyVisibleLayerChanged = true;
      }
      if (nowChanged || scheduleChanged || scheduleTimeChanged) {
        nowLayer.innerHTML = renderNowMarkerSvg(nextScale, visibleSeries, isToday, curMin);
        anyVisibleLayerChanged = true;
      }
      if (anyVisibleLayerChanged && !hoverController?.refreshHover()) {
        $("schedule-tooltip")?.classList.add("hidden");
      }
      return;
    }
  }

  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);
  const { schedulesHtml, cutoffsHtml } = renderSchedulesAndCutoffsSvg(nextScale, visibleSeries, isEmpty);
  const parts = [
    renderDefsSvg(series),
    `<g id="chart-grid-layer">${renderGridLinesSvg(nextScale)}</g>`,
    `<g id="chart-bands-layer">${renderBandsLayerSvg({
      scale: nextScale,
      actualBypassWindows,
      actualCoolingHidden,
      valloxHeatingWindows,
      valloxHeatingHidden
    })}</g>`,
    `<g id="chart-schedules-layer">${schedulesHtml}</g>`,
    `<g id="chart-readings-layer">${renderReadingsLayerSvg(nextScale, visibleSeries, actualHidden)}</g>`,
    `<g id="chart-fan-layer">${renderFanLayerSvg(nextScale, fanPctSeries, fanPctHidden)}</g>`,
    `<g id="chart-co2-layer">${renderCo2LayerSvg(nextScale, co2Series, co2Hidden)}</g>`,
    `<g id="chart-cutoff-layer">${cutoffsHtml}</g>`,
    `<g id="chart-now-layer">${renderNowMarkerSvg(nextScale, visibleSeries, isToday, curMin)}</g>`,
    `<g id="chart-hover-layer" style="display:none"></g>`
  ];
  svg.innerHTML = parts.join("");

  if (!hoverController?.refreshHover()) {
    $("schedule-tooltip")?.classList.add("hidden");
  }
}

export function initScheduleChart(getState: () => AppState | null): void {
  getStateRef = getState;
  const wrap = $("schedule-chart-wrap");
  const svg = $("schedule-chart");
  const tooltip = $("schedule-tooltip");
  if (!wrap || !svg || !tooltip) return;

  hoverController = createScheduleHoverController({
    wrap,
    svg,
    tooltip,
    getContext() {
      const actualHidden = resolveLegendHidden(ACTUAL_TEMPS_ID, getStateRef()?.rooms, legendHiddenOverrides);
      return {
        scale: scheduleScaleCache,
        selectedDay: selectedScheduleDay,
        actualHidden,
        visible: getVisibleSeries(scheduleSeriesCache, actualHidden),
        actualCoolingWindows: scheduleActualCoolingCache,
        cellPoints: scheduleCellPointsCache,
        valloxHeatingWindows: scheduleValloxHeatingCache,
        valloxHeatingPoints: scheduleValloxHeatingPointsCache,
        fanPctPoints: scheduleFanPctPointsCache,
        co2Points: scheduleCo2PointsCache
      };
    }
  });

  if (typeof ResizeObserver !== "undefined") {
    let resizeRaf = 0;
    new ResizeObserver(() => {
      if (resizeRaf) cancelAnimationFrame(resizeRaf);
      resizeRaf = requestAnimationFrame(() => {
        resizeRaf = 0;
        rerenderFromState();
      });
    }).observe(wrap);
  }
}
