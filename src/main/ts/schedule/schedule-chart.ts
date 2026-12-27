import { $, ALL_DAYS, buildRoomColorMap, DAY_LABELS, escapeHtml, resolveRoomColor } from "../core/dom.ts";
import { resolveTimeZone, zonedDayKey, zonedMinutesOfDay } from "../core/time.ts";
import {
  buildCellStateSeries,
  buildCo2Series,
  buildCoolingSchedule,
  buildFanPctSeries,
  buildRoomSchedule,
  buildRoomTempSeries,
  buildValloxHeatingSeries,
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
  TEMP_LOG_RETENTION_MS,
  VALLOX_TARGET_ID,
  type BooleanLogWindow,
  type CellBypassPoint,
  type Co2Point,
  type CoolingWindow,
  type FanPctPoint,
  type ValloxHeatingPoint
} from "./schedule-data.ts";
import {
  ACTUAL_COOLING_COLOR,
  CO2_PPM_COLOR,
  COOLING_COLOR,
  FAN_PCT_COLOR,
  renderGridSvg,
  renderNowMarkerSvg,
  renderSeriesSvg,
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
let lastBaseSig: string | null = null;
let lastNowSig: string | null = null;
let lastLegendSig: string | null = null;
let lastRenderedCurMin: number | null = null;
let scheduleSeriesCache: ScheduleSeriesItem[] = [];
let scheduleCoolingCache: CoolingWindow[] = [];
let scheduleActualCoolingCache: BooleanLogWindow[] = [];
let scheduleCellPointsCache: CellBypassPoint[] = [];
let scheduleValloxHeatingCache: BooleanLogWindow[] = [];
let scheduleValloxHeatingPointsCache: ValloxHeatingPoint[] = [];
let scheduleFanPctPointsCache: FanPctPoint[] = [];
let scheduleCo2PointsCache: Co2Point[] = [];
let scheduleScaleCache: ScheduleScale | null = null;
let hoverController: ScheduleHoverController | null = null;
let getStateRef: () => AppState | null = () => null;

function todayDayKey(nowMs: number, timeZone: string | null): DayKey {
  return zonedDayKey(nowMs, timeZone);
}

export function invalidateScheduleChart(): void {
  lastBaseSig = null;
  lastNowSig = null;
  lastLegendSig = null;
  lastRenderedCurMin = null;
}

function nowMinutes(nowMs: number, timeZone: string | null): number {
  return zonedMinutesOfDay(nowMs, timeZone);
}

export function renderScheduleChartFromState(st: AppState | null | undefined): void {
  if (!st) return;
  renderScheduleChart(
    st.rooms || [],
    st.timers || [],
    st.coolingTimers || [],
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
        lastBaseSig = null;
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
    lastBaseSig = null;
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
  enabledCoolingCount: number;
  coolingHidden: boolean;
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
  enabledCoolingCount,
  coolingHidden,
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
  if (enabledCoolingCount > 0) {
    items.push({ toggleId: "cooling", label: "Cooling", hidden: coolingHidden, swatchColor: COOLING_COLOR });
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
  coolingTimers: readonly WeeklyTimer[] = [],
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
  const today = todayDayKey(nowMs, tz);
  const dayState = resolveScheduleDay(selectedScheduleDay, lastObservedTodayKey, today);
  selectedScheduleDay = dayState.selectedDay;
  lastObservedTodayKey = dayState.lastTodayKey;
  const isToday = selectedScheduleDay === today;
  const curMin = nowMinutes(nowMs, tz);
  const cutoffBucket = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 600000);

  const firstLogEntry = roomTempLog?.length ? roomTempLog[0] : null;
  const lastLogEntry = roomTempLog?.length ? roomTempLog[roomTempLog.length - 1] : null;
  const resolvedHidden = collectHiddenLegendIds(rooms, legendHiddenOverrides, valloxTempTimers, heatingFinetune);
  const finetuneCutoff = resolveFinetuneControlCutoff(heatingFinetune, isToday, nowMs, tz);
  const baseSig = JSON.stringify({
    W,
    H,
    tz: tz || "local",
    day: selectedScheduleDay,
    today,
    cutoffBucket,
    hidden: resolvedHidden,
    finetuneCutoff,
    rooms: (rooms || []).map((r) => [r.id, r.name, r.setpoint]),
    timers: (timers || [])
      .filter((t) => t.dpt === "9.001")
      .map((t) => [t.id, t.enabled, t.roomId, t.targetValue, t.hour, t.minute, t.second, t.daysOfWeek, t.description]),
    coolingTimers: (coolingTimers || [])
      .map((t) => [t.id, t.enabled, t.durationMinutes, t.hour, t.minute, t.daysOfWeek, t.description]),
    valloxTempTimers: (valloxTempTimers || [])
      .map((t) => [t.id, t.enabled, t.targetTempC, t.hour, t.minute, t.daysOfWeek, t.description]),
    valloxTarget: [valloxInfo?.homeTargetTempC ?? null, valloxInfo?.awayTargetTempC ?? null],
    tempLogMeta: [roomTempLog?.length || 0, firstLogEntry?.ts ?? null, lastLogEntry]
  });
  const nowSig = isToday ? `${selectedScheduleDay}:${curMin}` : "not-today";
  const actualHidden = resolveLegendHidden(ACTUAL_TEMPS_ID, rooms, legendHiddenOverrides);
  const needsTimeRecompute = shouldRecomputeScheduleForTimeChange(
    scheduleSeriesCache, isToday, lastRenderedCurMin, curMin
  );

  if (baseSig === lastBaseSig && !needsTimeRecompute) {
    if (nowSig === lastNowSig) return;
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

  lastBaseSig = baseSig;
  lastNowSig = nowSig;
  lastRenderedCurMin = curMin;
  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);

  renderDayPills(today);

  const roomColorMap = buildRoomColorMap(rooms);
  const series: ScheduleSeriesItem[] = (rooms || []).map((room, idx) => {
    const color = resolveRoomColor(room.id, roomColorMap, idx).color;
    const built = buildRoomSchedule(room, timers, selectedScheduleDay, isToday, curMin);
    const tempSeries = buildRoomTempSeries(roomTempLog, room.id, selectedScheduleDay, nowMs, tz);
    return {
      ...built,
      tempSeries,
      color,
      hidden: resolveLegendHidden(room.id, rooms, legendHiddenOverrides, valloxTempTimers, heatingFinetune),
      finetuneCutoff: room.id === "elutuba" ? finetuneCutoff : null
    };
  });

  const valloxBuilt = buildValloxTempSchedule(valloxInfo, valloxTempTimers, selectedScheduleDay, isToday, curMin);
  if (valloxBuilt.effectiveSegments.length > 0 || valloxBuilt.timerCount > 0) {
    series.push({
      ...valloxBuilt,
      tempSeries: { roomId: VALLOX_TARGET_ID, points: [], runs: [] },
      color: VALLOX_TARGET_COLOR,
      hidden: resolveLegendHidden(VALLOX_TARGET_ID, rooms, legendHiddenOverrides, valloxTempTimers)
    });
  }
  scheduleSeriesCache = series;

  const coolingWindows = buildCoolingSchedule(coolingTimers, selectedScheduleDay);
  const coolingHidden = resolveLegendHidden("cooling", rooms, legendHiddenOverrides);
  const enabledCoolingCount = (coolingTimers || []).filter((t) => t.enabled === true).length;
  scheduleCoolingCache = coolingHidden ? [] : coolingWindows;

  const cellSeries = buildCellStateSeries(roomTempLog, selectedScheduleDay, nowMs, tz);
  const actualBypassWindows = cellSeries.bypassWindows;
  const actualCoolingHidden = resolveLegendHidden(ACTUAL_COOLING_ID, rooms, legendHiddenOverrides);
  const hasCellLog = cellSeries.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.cellBypass === "boolean"));
  scheduleActualCoolingCache = actualCoolingHidden ? [] : actualBypassWindows;
  scheduleCellPointsCache = actualCoolingHidden ? [] : cellSeries.points;

  const valloxHeatingSeries = buildValloxHeatingSeries(roomTempLog, selectedScheduleDay, nowMs, tz);
  const valloxHeatingWindows = valloxHeatingSeries.heatingWindows;
  const valloxHeatingHidden = resolveLegendHidden(VALLOX_HEATING_ID, rooms, legendHiddenOverrides);
  const hasValloxHeatingLog = valloxHeatingSeries.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.valloxHeating === "boolean"));
  scheduleValloxHeatingCache = valloxHeatingHidden ? [] : valloxHeatingWindows;
  scheduleValloxHeatingPointsCache = valloxHeatingHidden ? [] : valloxHeatingSeries.points;

  const fanPctSeries = buildFanPctSeries(roomTempLog, selectedScheduleDay, nowMs, tz);
  const fanPctHidden = resolveLegendHidden(FAN_PCT_ID, rooms, legendHiddenOverrides);
  const hasFanPctLog = fanPctSeries.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.fanPct === "number"));
  scheduleFanPctPointsCache = fanPctHidden ? [] : fanPctSeries.points;

  const co2Series = buildCo2Series(roomTempLog, selectedScheduleDay, nowMs, tz);
  const co2Hidden = resolveLegendHidden(CO2_PPM_ID, rooms, legendHiddenOverrides);
  const hasCo2Log = co2Series.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.co2Ppm === "number"));
  scheduleCo2PointsCache = co2Hidden ? [] : co2Series.points;

  const totalDayTempPoints = series.reduce((sum, s) => sum + (s.tempSeries?.points?.length || 0), 0);
  renderLegend({
    legendEl,
    series,
    actualHidden,
    roomTempLog,
    totalDayTempPoints,
    enabledCoolingCount,
    coolingHidden,
    hasCellLog,
    actualCoolingHidden,
    hasValloxHeatingLog,
    valloxHeatingHidden,
    hasFanPctLog,
    fanPctHidden,
    hasCo2Log,
    co2Hidden
  });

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
  scheduleScaleCache = {
    W, H, padL, padR, padT, padB, plotW, plotH,
    showTempAxis, yMin, yMax, xOf, yOf,
    showFanAxis, fanAxisX, pctMin, pctMax, pctStep, yOfPct,
    showCo2Axis, co2AxisX, co2Min, co2Max, co2Step, yOfCo2
  };

  const parts = [
    ...renderGridSvg(scheduleScaleCache, series),
    ...renderSeriesSvg({
      scale: scheduleScaleCache,
      visibleSeries,
      coolingWindows,
      coolingHidden,
      actualBypassWindows,
      actualCoolingHidden,
      valloxHeatingWindows,
      valloxHeatingHidden,
      actualHidden,
      fanPctSeries,
      fanPctHidden,
      co2Series,
      co2Hidden
    }),
    `<g id="chart-now-layer">${renderNowMarkerSvg(scheduleScaleCache, visibleSeries, isToday, curMin)}</g>`,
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
        coolingWindows: scheduleCoolingCache,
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
