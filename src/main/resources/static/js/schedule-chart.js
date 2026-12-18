import { $, ALL_DAYS, buildRoomColorMap, DAY_LABELS, escapeHtml, JS_DAY_TO_KEY, resolveRoomColor } from "./core/dom.js";
import { isRecentTouchScroll } from "./core/touch-guard.js";
import {
  areaPathFromSegments,
  booleanWindowAtMinute,
  buildCellStateSeries,
  buildCo2Series,
  buildCoolingSchedule,
  buildFanPctSeries,
  buildRoomSchedule,
  buildRoomTempSeries,
  buildValloxHeatingSeries,
  buildValloxTempSchedule,
  cellBypassWindowAtMinute,
  CO2_PPM_ID,
  co2PpmToY,
  collectHiddenLegendIds,
  computeCo2Domain,
  computeFanPctDomain,
  coolingAtMinute,
  FAN_PCT_ID,
  fanPctToY,
  fmtMinutes,
  loggedBucketAtMinute,
  loggedCellStateAtMinute,
  loggedCo2AtMinute,
  loggedFanPctAtMinute,
  loggedTempAtMinute,
  polylinePathFromPoints,
  resolveLegendHidden,
  resolveScheduleDay,
  shouldRecomputeScheduleForTimeChange,
  stepPathFromSegments,
  TEMP_LOG_RETENTION_MS,
  VALLOX_TARGET_ID,
  valueAtMinute
} from "./schedule-data.js";

const ACTUAL_TEMPS_ID = "actual-temps";
const ACTUAL_COOLING_ID = "actual-cooling";
const VALLOX_HEATING_ID = "vallox-heating";
const VALLOX_TARGET_COLOR = "var(--chart-vallox-target)";
const COOLING_COLOR = "var(--chart-cooling)";
const ACTUAL_COOLING_COLOR = "var(--chart-actual-cooling)";
const VALLOX_HEATING_COLOR = "var(--chart-vallox-heating)";
const FAN_PCT_COLOR = "var(--chart-fan)";
const CO2_PPM_COLOR = "var(--co2-chart)";
const HEAT_RECOVERY_COLOR = "var(--chart-heat-recovery)";

let lastObservedTodayKey = JS_DAY_TO_KEY[new Date().getDay()];
let selectedScheduleDay = lastObservedTodayKey;
const legendHiddenOverrides = new Map();
let lastBaseSig = null;
let lastNowSig = null;
let lastLegendSig = null;
let lastRenderedCurMin = null;
let scheduleSeriesCache = [];
let scheduleCoolingCache = [];
let scheduleActualCoolingCache = [];
let scheduleCellPointsCache = [];
let scheduleValloxHeatingCache = [];
let scheduleValloxHeatingPointsCache = [];
let scheduleFanPctPointsCache = [];
let scheduleCo2PointsCache = [];
let scheduleScaleCache = null;
let lastHoverClientX = null;
let activeHoverUpdater = null;
let getStateRef = () => null;

function todayDayKey() {
  return JS_DAY_TO_KEY[new Date().getDay()];
}

export function invalidateScheduleChart() {
  lastBaseSig = null;
  lastNowSig = null;
  lastLegendSig = null;
  lastRenderedCurMin = null;
}

function nowMinutes() {
  const d = new Date();
  return d.getHours() * 60 + d.getMinutes();
}

export function renderScheduleChartFromState(st) {
  if (!st) return;
  renderScheduleChart(
    st.rooms || [],
    st.timers || [],
    st.coolingTimers || [],
    st.valloxTempTimers || [],
    st.connections?.vallox || null,
    st.roomTempLog || []
  );
}

function rerenderFromState() {
  renderScheduleChartFromState(getStateRef());
}

function getVisibleSeries(series, actualHidden) {
  return series.filter((s) =>
    !s.hidden && (s.effectiveSegments.length > 0 || (!actualHidden && (s.tempSeries?.points?.length || 0) > 0))
  );
}

function computeYDomain(visibleSeries, actualHidden) {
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

function renderDayPills(today) {
  const wrap = $("schedule-day-pills");
  if (!wrap) return;
  let buttons = wrap.querySelectorAll("[data-sched-day]");
  if (buttons.length !== ALL_DAYS.length) {
    wrap.innerHTML = ALL_DAYS.map((d) =>
      `<button type="button" class="schedule-day-btn" data-sched-day="${d}"></button>`
    ).join("");
    buttons = wrap.querySelectorAll("[data-sched-day]");
    buttons.forEach((btn) => {
      btn.textContent = DAY_LABELS[btn.dataset.schedDay];
      btn.addEventListener("click", () => {
        selectedScheduleDay = btn.dataset.schedDay;
        lastBaseSig = null;
        lastNowSig = null;
        rerenderFromState();
      });
    });
  }
  buttons.forEach((btn) => {
    const d = btn.dataset.schedDay;
    btn.classList.toggle("active", d === selectedScheduleDay);
    btn.classList.toggle("is-today", d === today);
    btn.title = d === today ? `${DAY_LABELS[d]} (Today)` : DAY_LABELS[d];
  });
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
}) {
  const btn = document.createElement("button");
  btn.type = "button";
  btn.dataset.legendId = toggleId;
  btn.className = "legend-chip" + (hidden ? " off" : "");
  let iconHtml;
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

function renderLegend(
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
) {
  const items = series.map((s) => ({
    toggleId: s.room.id,
    label: s.room.name,
    hidden: s.hidden,
    swatchColor: s.color,
    dotted: false,
    striped: null,
    dashed: false,
    solidLine: false
  }));
  if ((roomTempLog && roomTempLog.length > 0) || totalDayTempPoints > 0) {
    items.push({
      toggleId: ACTUAL_TEMPS_ID,
      label: "Readings",
      hidden: actualHidden,
      swatchColor: null,
      dotted: true,
      striped: null,
      dashed: false,
      solidLine: false
    });
  }
  if (enabledCoolingCount > 0) {
    items.push({
      toggleId: "cooling",
      label: "Cooling",
      hidden: coolingHidden,
      swatchColor: COOLING_COLOR,
      dotted: false,
      striped: null,
      dashed: false,
      solidLine: false
    });
  }
  if (hasCellLog) {
    items.push({
      toggleId: ACTUAL_COOLING_ID,
      label: "Cell Bypass",
      hidden: actualCoolingHidden,
      swatchColor: ACTUAL_COOLING_COLOR,
      dotted: false,
      striped: "blue",
      dashed: false,
      solidLine: false
    });
  }
  if (hasValloxHeatingLog) {
    items.push({
      toggleId: VALLOX_HEATING_ID,
      label: "Vallox Heating",
      hidden: valloxHeatingHidden,
      swatchColor: VALLOX_HEATING_COLOR,
      dotted: false,
      striped: "red",
      dashed: false,
      solidLine: false
    });
  }
  if (hasFanPctLog) {
    items.push({
      toggleId: FAN_PCT_ID,
      label: "Fan %",
      hidden: fanPctHidden,
      swatchColor: FAN_PCT_COLOR,
      dotted: false,
      striped: null,
      dashed: true,
      solidLine: false
    });
  }
  if (hasCo2Log) {
    items.push({
      toggleId: CO2_PPM_ID,
      label: "CO₂",
      hidden: co2Hidden,
      swatchColor: CO2_PPM_COLOR,
      dotted: false,
      striped: null,
      dashed: false,
      solidLine: true
    });
  }

  const structSig = items
    .map((i) => `${i.toggleId}:${i.label}:${i.swatchColor || ""}:${i.dotted ? 1 : 0}:${i.striped || ""}:${i.dashed ? 1 : 0}:${i.solidLine ? 1 : 0}`)
    .join("|");
  if (structSig === lastLegendSig) {
    for (const item of items) {
      const btn = [...legendEl.children].find((el) => el.dataset.legendId === item.toggleId);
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

function renderGridSvg(scale, series) {
  const {
    W, H, padL, padR, padT, plotH,
    showTempAxis, yMin, yMax, xOf, yOf,
    showFanAxis, fanAxisX, pctMin, pctMax, pctStep, yOfPct,
    showCo2Axis, co2AxisX, co2Min, co2Max, co2Step, yOfCo2
  } = scale;
  const parts = ["<defs>"];
  parts.push(`
    <pattern id="pat-actual-cooling" width="8" height="8" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
      <rect width="8" height="8" fill="${ACTUAL_COOLING_COLOR}" fill-opacity="0.12"/>
      <line x1="0" y1="0" x2="0" y2="8" stroke="${ACTUAL_COOLING_COLOR}" stroke-width="2" stroke-opacity="0.34"/>
    </pattern>
    <pattern id="pat-vallox-heating" width="8" height="8" patternUnits="userSpaceOnUse" patternTransform="rotate(-45)">
      <rect width="8" height="8" fill="${VALLOX_HEATING_COLOR}" fill-opacity="0.12"/>
      <line x1="0" y1="0" x2="0" y2="8" stroke="${VALLOX_HEATING_COLOR}" stroke-width="2" stroke-opacity="0.34"/>
    </pattern>
  `);
  for (const s of series) {
    parts.push(`
      <linearGradient id="grad-${escapeHtml(s.room.id)}" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0%" style="stop-color:${s.color}" stop-opacity="0.16"/>
        <stop offset="100%" style="stop-color:${s.color}" stop-opacity="0.01"/>
      </linearGradient>
    `);
  }
  parts.push("</defs>");

  if (showTempAxis) {
    const ySpan = yMax - yMin;
    const yStep = ySpan > 14 ? 4 : (ySpan > 8 ? 2 : 1);
    for (let t = yMin; t <= yMax; t += yStep) {
      const y = yOf(t).toFixed(1);
      parts.push(`<line class="chart-grid" x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}"/>`);
      parts.push(`<text class="chart-axis-text" x="${padL - 4}" y="${(Number(y) + 4).toFixed(1)}" text-anchor="end">${t}°</text>`);
    }
  } else if (showFanAxis && yOfPct) {
    for (let pct = pctMin; pct <= pctMax; pct += pctStep) {
      const y = yOfPct(pct).toFixed(1);
      parts.push(`<line class="chart-grid" x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}"/>`);
    }
  } else if (showCo2Axis && yOfCo2) {
    for (let ppm = co2Min; ppm <= co2Max; ppm += co2Step) {
      const y = yOfCo2(ppm).toFixed(1);
      parts.push(`<line class="chart-grid" x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}"/>`);
    }
  } else {
    parts.push(`<line class="chart-grid" x1="${padL}" y1="${padT.toFixed(1)}" x2="${W - padR}" y2="${padT.toFixed(1)}"/>`);
    parts.push(`<line class="chart-grid" x1="${padL}" y1="${(padT + plotH).toFixed(1)}" x2="${W - padR}" y2="${(padT + plotH).toFixed(1)}"/>`);
  }

  const tickLen = 3;
  const labelOffset = 4;

  if (showFanAxis && yOfPct) {
    const axisX = fanAxisX.toFixed(1);
    parts.push(`<line class="chart-axis-line-pct" x1="${axisX}" y1="${padT}" x2="${axisX}" y2="${padT + plotH}"/>`);
    for (let pct = pctMin; pct <= pctMax; pct += pctStep) {
      const y = yOfPct(pct).toFixed(1);
      parts.push(`<line class="chart-axis-line-pct" x1="${axisX}" y1="${y}" x2="${(fanAxisX + tickLen).toFixed(1)}" y2="${y}"/>`);
      parts.push(`<text class="chart-axis-text chart-axis-text-pct" x="${(fanAxisX + labelOffset).toFixed(1)}" y="${(Number(y) + 4).toFixed(1)}" text-anchor="start">${pct}%</text>`);
    }
  }

  if (showCo2Axis && yOfCo2) {
    const axisX = co2AxisX.toFixed(1);
    parts.push(`<line class="chart-axis-line-co2" x1="${axisX}" y1="${padT}" x2="${axisX}" y2="${padT + plotH}"/>`);
    parts.push(`<text class="chart-axis-text chart-axis-text-co2 chart-axis-unit-co2" x="${(co2AxisX + labelOffset).toFixed(1)}" y="${padT - 9}" text-anchor="start">ppm</text>`);
    for (let ppm = co2Min; ppm <= co2Max; ppm += co2Step) {
      const y = yOfCo2(ppm).toFixed(1);
      parts.push(`<line class="chart-axis-line-co2" x1="${axisX}" y1="${y}" x2="${(co2AxisX + tickLen).toFixed(1)}" y2="${y}"/>`);
      parts.push(`<text class="chart-axis-text chart-axis-text-co2" x="${(co2AxisX + labelOffset).toFixed(1)}" y="${(Number(y) + 4).toFixed(1)}" text-anchor="start">${ppm}</text>`);
    }
  }

  const hourStep = W < 460 ? 6 : 3;
  for (let h = 0; h <= 24; h += hourStep) {
    const x = xOf(h * 60).toFixed(1);
    parts.push(`<line class="chart-grid" x1="${x}" y1="${padT}" x2="${x}" y2="${padT + plotH}"/>`);
    const anchor = h === 0 ? "start" : (h === 24 ? "end" : "middle");
    parts.push(`<text class="chart-axis-text" x="${x}" y="${H - 7}" text-anchor="${anchor}">${String(h).padStart(2, "0")}:00</text>`);
  }
  return parts;
}

function renderStripedBandsSvg(parts, windows, patternId, color, padT, plotH, xOf, bottomBarOffset = 4) {
  const bottomBarY = (padT + plotH - bottomBarOffset).toFixed(1);
  for (const w of windows) {
    const x1 = xOf(w.start);
    const x2 = xOf(w.end);
    const rectW = Math.max(4, x2 - x1);
    parts.push(`<rect x="${x1.toFixed(1)}" y="${padT}" width="${rectW.toFixed(1)}" height="${plotH}" fill="url(#${patternId})"/>`);
    parts.push(`<rect x="${x1.toFixed(1)}" y="${bottomBarY}" width="${rectW.toFixed(1)}" height="3.5" fill="${color}"/>`);
    parts.push(`<line x1="${x1.toFixed(1)}" y1="${padT}" x2="${x1.toFixed(1)}" y2="${padT + plotH}" stroke="${color}" stroke-width="1" opacity="0.55"/>`);
    parts.push(`<line x1="${(x1 + rectW).toFixed(1)}" y1="${padT}" x2="${(x1 + rectW).toFixed(1)}" y2="${padT + plotH}" stroke="${color}" stroke-width="1" opacity="0.55"/>`);
  }
}

function renderSeriesSvg(
  scale,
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
) {
  const { W, H, padT, plotH, xOf, yOf, yOfPct, yOfCo2 } = scale;
  const parts = [];

  if (!coolingHidden && coolingWindows.length > 0) {
    for (const cw of coolingWindows) {
      const x1 = xOf(cw.start);
      const x2 = xOf(cw.end);
      const rectW = Math.max(4, x2 - x1);
      parts.push(`<rect x="${x1.toFixed(1)}" y="${padT}" width="${rectW.toFixed(1)}" height="${plotH}" fill="${COOLING_COLOR}" fill-opacity="0.14"/>`);
      parts.push(`<rect x="${x1.toFixed(1)}" y="${padT}" width="${rectW.toFixed(1)}" height="4" fill="${COOLING_COLOR}"/>`);
      parts.push(`<line x1="${x1.toFixed(1)}" y1="${padT}" x2="${x1.toFixed(1)}" y2="${padT + plotH}" stroke="${COOLING_COLOR}" stroke-width="1.2" stroke-dasharray="3 3" opacity="0.65"/>`);
    }
  }

  if (!actualCoolingHidden && actualBypassWindows.length > 0) {
    renderStripedBandsSvg(parts, actualBypassWindows, "pat-actual-cooling", ACTUAL_COOLING_COLOR, padT, plotH, xOf, 4);
  }

  if (!valloxHeatingHidden && valloxHeatingWindows.length > 0) {
    renderStripedBandsSvg(parts, valloxHeatingWindows, "pat-vallox-heating", VALLOX_HEATING_COLOR, padT, plotH, xOf, 8);
  }

  const hasVisibleFan = !fanPctHidden && (fanPctSeries?.runs?.length || 0) > 0;
  const hasVisibleCo2 = !co2Hidden && (co2Series?.runs?.length || 0) > 0;
  const hasVisibleOverlays = (!coolingHidden && coolingWindows.length > 0)
    || (!actualCoolingHidden && actualBypassWindows.length > 0)
    || (!valloxHeatingHidden && valloxHeatingWindows.length > 0)
    || hasVisibleFan
    || hasVisibleCo2;
  if (!visibleSeries.length && !hasVisibleOverlays) {
    parts.push(`<text class="chart-axis-text" x="${W / 2}" y="${H / 2}" text-anchor="middle">No schedule data visible</text>`);
    return parts;
  }

  for (const s of visibleSeries) {
    if (s.effectiveSegments.length > 0) {
      parts.push(`<path d="${areaPathFromSegments(s.effectiveSegments, xOf, yOf, padT + plotH)}" fill="url(#grad-${escapeHtml(s.room.id)})"/>`);
      if (s.effectiveSegments !== s.scheduledSegments) {
        parts.push(`<path d="${stepPathFromSegments(s.scheduledSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="1.5" stroke-dasharray="4 4" opacity="0.45"/>`);
      }
      const dashAttr = s.timerCount === 0 ? ` stroke-dasharray="6 4"` : "";
      parts.push(`<path d="${stepPathFromSegments(s.effectiveSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.5" stroke-linejoin="round" stroke-linecap="round"${dashAttr}/>`);
      for (const ev of s.transitions) {
        parts.push(`<circle cx="${xOf(ev.min).toFixed(1)}" cy="${yOf(ev.temp).toFixed(1)}" r="3.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.5"/>`);
      }
    }
    if (!actualHidden && s.tempSeries?.runs?.length) {
      for (const run of s.tempSeries.runs) {
        if (run.length === 1) {
          parts.push(`<circle cx="${xOf(run[0].min).toFixed(1)}" cy="${yOf(run[0].temp).toFixed(1)}" r="3" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.2"/>`);
        } else {
          parts.push(`<path d="${polylinePathFromPoints(run, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.2" stroke-dasharray="2 4.5" stroke-linecap="round" stroke-linejoin="round" opacity="0.95"/>`);
        }
      }
      const lastPt = s.tempSeries.points[s.tempSeries.points.length - 1];
      if (lastPt) {
        parts.push(`<circle cx="${xOf(lastPt.min).toFixed(1)}" cy="${yOf(lastPt.temp).toFixed(1)}" r="3.4" fill="var(--bg-elev)" stroke="${s.color}" stroke-width="2"/>`);
      }
    }
  }

  if (hasVisibleFan && yOfPct) {
    for (const run of fanPctSeries.runs) {
      if (run.length === 1) {
        parts.push(`<circle cx="${xOf(run[0].min).toFixed(1)}" cy="${yOfPct(run[0].pct).toFixed(1)}" r="3" fill="${FAN_PCT_COLOR}" stroke="var(--bg-elev)" stroke-width="1.2"/>`);
      } else {
        parts.push(`<path d="${polylinePathFromPoints(run, xOf, yOfPct, "pct")}" fill="none" stroke="${FAN_PCT_COLOR}" stroke-width="2" stroke-dasharray="5 3" stroke-linecap="round" stroke-linejoin="round" opacity="0.92"/>`);
      }
    }
    const lastFanPt = fanPctSeries.points[fanPctSeries.points.length - 1];
    if (lastFanPt) {
      parts.push(`<circle cx="${xOf(lastFanPt.min).toFixed(1)}" cy="${yOfPct(lastFanPt.pct).toFixed(1)}" r="3.4" fill="var(--bg-elev)" stroke="${FAN_PCT_COLOR}" stroke-width="2"/>`);
    }
  }

  if (hasVisibleCo2 && yOfCo2) {
    for (const run of co2Series.runs) {
      if (run.length === 1) {
        parts.push(`<circle cx="${xOf(run[0].min).toFixed(1)}" cy="${yOfCo2(run[0].ppm).toFixed(1)}" r="3" fill="${CO2_PPM_COLOR}" stroke="var(--bg-elev)" stroke-width="1.2"/>`);
      } else {
        parts.push(`<path d="${polylinePathFromPoints(run, xOf, yOfCo2, "ppm")}" fill="none" stroke="${CO2_PPM_COLOR}" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" opacity="0.92"/>`);
      }
    }
    const lastCo2Pt = co2Series.points[co2Series.points.length - 1];
    if (lastCo2Pt) {
      parts.push(`<circle cx="${xOf(lastCo2Pt.min).toFixed(1)}" cy="${yOfCo2(lastCo2Pt.ppm).toFixed(1)}" r="3.4" fill="var(--bg-elev)" stroke="${CO2_PPM_COLOR}" stroke-width="2"/>`);
    }
  }

  return parts;
}

function renderNowMarkerSvg(scale, visibleSeries, isToday, curMin) {
  if (!isToday || !scale) return "";
  const { W, padL, padR, padT, plotW, plotH, xOf, yOf } = scale;
  const rawNowX = xOf(curMin);
  const nowX = rawNowX.toFixed(1);
  const nowTagX = (plotW > 68
    ? Math.min(W - padR - 34, Math.max(padL + 34, rawNowX))
    : rawNowX).toFixed(1);
  const parts = [
    `<line class="chart-now-line" x1="${nowX}" y1="${padT}" x2="${nowX}" y2="${padT + plotH}"/>`,
    `<text class="chart-now-tag" x="${nowTagX}" y="${padT - 5}" text-anchor="middle">NOW ${fmtMinutes(curMin)}</text>`
  ];
  for (const s of visibleSeries) {
    const seg = valueAtMinute(s.effectiveSegments, curMin);
    if (seg) {
      parts.push(`<circle cx="${nowX}" cy="${yOf(seg.temp).toFixed(1)}" r="4.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="2"/>`);
    }
  }
  return parts.join("");
}

export function renderScheduleChart(
  rooms,
  timers,
  coolingTimers = [],
  valloxTempTimers = [],
  valloxInfo = null,
  roomTempLog = []
) {
  const svg = $("schedule-chart");
  const wrap = $("schedule-chart-wrap");
  const legendEl = $("schedule-legend");
  if (!svg || !wrap || !legendEl) return;
  if (wrap.clientWidth === 0) return;

  const W = Math.max(320, Math.round(wrap.clientWidth));
  const H = Math.max(200, Math.round(wrap.clientHeight || 260));
  const nowMs = Date.now();
  const today = todayDayKey();
  const dayState = resolveScheduleDay(selectedScheduleDay, lastObservedTodayKey, today);
  selectedScheduleDay = dayState.selectedDay;
  lastObservedTodayKey = dayState.lastTodayKey;
  const isToday = selectedScheduleDay === today;
  const curMin = nowMinutes();
  const cutoffBucket = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 600000);

  const firstLogEntry = roomTempLog?.length ? roomTempLog[0] : null;
  const lastLogEntry = roomTempLog?.length ? roomTempLog[roomTempLog.length - 1] : null;
  const resolvedHidden = collectHiddenLegendIds(rooms, legendHiddenOverrides, valloxTempTimers);
  const baseSig = JSON.stringify({
    W,
    H,
    day: selectedScheduleDay,
    today,
    cutoffBucket,
    hidden: resolvedHidden,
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
      if (lastHoverClientX !== null && activeHoverUpdater) {
        activeHoverUpdater(lastHoverClientX);
      }
      return;
    }
  }

  lastBaseSig = baseSig;
  lastNowSig = nowSig;
  lastRenderedCurMin = curMin;
  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);

  renderDayPills(today);

  const roomColorMap = buildRoomColorMap(rooms);
  const series = (rooms || []).map((room, idx) => {
    const color = resolveRoomColor(room.id, roomColorMap, idx).color;
    const built = buildRoomSchedule(room, timers, selectedScheduleDay, isToday, curMin);
    const tempSeries = buildRoomTempSeries(roomTempLog, room.id, selectedScheduleDay, nowMs);
    return { ...built, tempSeries, color, hidden: resolveLegendHidden(room.id, rooms, legendHiddenOverrides) };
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

  const cellSeries = buildCellStateSeries(roomTempLog, selectedScheduleDay, nowMs);
  const actualBypassWindows = cellSeries.bypassWindows;
  const actualCoolingHidden = resolveLegendHidden(ACTUAL_COOLING_ID, rooms, legendHiddenOverrides);
  const hasCellLog = cellSeries.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.cellBypass === "boolean"));
  scheduleActualCoolingCache = actualCoolingHidden ? [] : actualBypassWindows;
  scheduleCellPointsCache = actualCoolingHidden ? [] : cellSeries.points;

  const valloxHeatingSeries = buildValloxHeatingSeries(roomTempLog, selectedScheduleDay, nowMs);
  const valloxHeatingWindows = valloxHeatingSeries.heatingWindows;
  const valloxHeatingHidden = resolveLegendHidden(VALLOX_HEATING_ID, rooms, legendHiddenOverrides);
  const hasValloxHeatingLog = valloxHeatingSeries.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.valloxHeating === "boolean"));
  scheduleValloxHeatingCache = valloxHeatingHidden ? [] : valloxHeatingWindows;
  scheduleValloxHeatingPointsCache = valloxHeatingHidden ? [] : valloxHeatingSeries.points;

  const fanPctSeries = buildFanPctSeries(roomTempLog, selectedScheduleDay, nowMs);
  const fanPctHidden = resolveLegendHidden(FAN_PCT_ID, rooms, legendHiddenOverrides);
  const hasFanPctLog = fanPctSeries.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.fanPct === "number"));
  scheduleFanPctPointsCache = fanPctHidden ? [] : fanPctSeries.points;

  const co2Series = buildCo2Series(roomTempLog, selectedScheduleDay, nowMs);
  const co2Hidden = resolveLegendHidden(CO2_PPM_ID, rooms, legendHiddenOverrides);
  const hasCo2Log = co2Series.points.length > 0
    || (Array.isArray(roomTempLog) && roomTempLog.some((e) => typeof e?.co2Ppm === "number"));
  scheduleCo2PointsCache = co2Hidden ? [] : co2Series.points;

  const totalDayTempPoints = series.reduce((sum, s) => sum + (s.tempSeries?.points?.length || 0), 0);
  renderLegend(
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
  );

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
  const xOf = (min) => padL + (min / 1440) * plotW;
  const yOf = (temp) => padT + ((yMax - temp) / (yMax - yMin)) * plotH;
  const yOfPct = (pct) => fanPctToY(pct, padT, plotH, pctMin, pctMax);
  const yOfCo2 = (ppm) => co2PpmToY(ppm, padT, plotH, co2Min, co2Max);
  scheduleScaleCache = {
    W, H, padL, padR, padT, padB, plotW, plotH,
    showTempAxis, yMin, yMax, xOf, yOf,
    showFanAxis, fanAxisX, pctMin, pctMax, pctStep, yOfPct,
    showCo2Axis, co2AxisX, co2Min, co2Max, co2Step, yOfCo2
  };

  const parts = [
    ...renderGridSvg(scheduleScaleCache, series),
    ...renderSeriesSvg(
      scheduleScaleCache,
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
    ),
    `<g id="chart-now-layer">${renderNowMarkerSvg(scheduleScaleCache, visibleSeries, isToday, curMin)}</g>`,
    `<g id="chart-hover-layer" style="display:none"></g>`
  ];
  svg.innerHTML = parts.join("");

  if (lastHoverClientX !== null && activeHoverUpdater) {
    activeHoverUpdater(lastHoverClientX);
  } else {
    $("schedule-tooltip")?.classList.add("hidden");
  }
}

export function initScheduleChart(getState) {
  getStateRef = getState;
  const wrap = $("schedule-chart-wrap");
  const svg = $("schedule-chart");
  const tt = $("schedule-tooltip");
  if (!wrap || !svg || !tt) return;

  function clearHover() {
    lastHoverClientX = null;
    const hoverLayer = svg.querySelector("#chart-hover-layer");
    if (hoverLayer) hoverLayer.style.display = "none";
    tt.classList.add("hidden");
  }

  function updateHover(clientX) {
    if (!scheduleScaleCache) return;
    const rect = svg.getBoundingClientRect();
    if (rect.width <= 0) return;

    const actualHidden = resolveLegendHidden(ACTUAL_TEMPS_ID, getStateRef()?.rooms, legendHiddenOverrides);
    const visible = getVisibleSeries(scheduleSeriesCache, actualHidden);
    if (
      !visible.length &&
      !scheduleCoolingCache.length &&
      !scheduleActualCoolingCache.length &&
      !scheduleCellPointsCache.length &&
      !scheduleValloxHeatingCache.length &&
      !scheduleValloxHeatingPointsCache.length &&
      !scheduleFanPctPointsCache.length &&
      !scheduleCo2PointsCache.length
    ) {
      clearHover();
      return;
    }

    lastHoverClientX = clientX;
    const { W, padL, padT, plotW, plotH, xOf, yOf, yOfPct, yOfCo2 } = scheduleScaleCache;
    const svgX = ((clientX - rect.left) / rect.width) * W;
    const clampedX = Math.max(padL, Math.min(padL + plotW, svgX));
    let min = ((clampedX - padL) / plotW) * 1440;

    let snapped = Math.round(min / 5) * 5;
    let bestSnapDist = 11;
    for (const s of visible) {
      for (const ev of s.transitions) {
        const d = Math.abs(ev.min - min);
        if (d < bestSnapDist) {
          bestSnapDist = d;
          snapped = ev.min;
        }
      }
    }
    for (const cw of scheduleCoolingCache) {
      const ds = Math.abs(cw.start - min);
      if (ds < bestSnapDist) {
        bestSnapDist = ds;
        snapped = cw.start;
      }
    }
    for (const aw of [...scheduleActualCoolingCache, ...scheduleValloxHeatingCache]) {
      const ds = Math.abs(aw.start - min);
      if (ds < bestSnapDist) {
        bestSnapDist = ds;
        snapped = aw.start;
      }
      const de = Math.abs(aw.end - min);
      if (de < bestSnapDist) {
        bestSnapDist = de;
        snapped = aw.end;
      }
    }
    min = Math.max(0, Math.min(1439, snapped));

    const hoverLayer = svg.querySelector("#chart-hover-layer");
    if (hoverLayer) {
      const hx = xOf(min).toFixed(1);
      const items = [`<line class="chart-crosshair" x1="${hx}" y1="${padT}" x2="${hx}" y2="${padT + plotH}"/>`];
      for (const s of visible) {
        const seg = valueAtMinute(s.effectiveSegments, min);
        if (seg) {
          items.push(`<circle cx="${hx}" cy="${yOf(seg.temp).toFixed(1)}" r="5" fill="${s.color}" stroke="#ffffff" stroke-width="2"/>`);
        }
        if (!actualHidden && s.tempSeries?.points?.length) {
          const logged = loggedTempAtMinute(s.tempSeries.points, min);
          if (logged) {
            items.push(`<circle cx="${xOf(logged.min).toFixed(1)}" cy="${yOf(logged.temp).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${s.color}" stroke-width="2.4"/>`);
          }
        }
      }
      const hoverFanPt = loggedFanPctAtMinute(scheduleFanPctPointsCache, min);
      if (hoverFanPt && yOfPct) {
        items.push(`<circle cx="${xOf(hoverFanPt.min).toFixed(1)}" cy="${yOfPct(hoverFanPt.pct).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${FAN_PCT_COLOR}" stroke-width="2.4"/>`);
      }
      const hoverCo2Pt = loggedCo2AtMinute(scheduleCo2PointsCache, min);
      if (hoverCo2Pt && yOfCo2) {
        items.push(`<circle cx="${xOf(hoverCo2Pt.min).toFixed(1)}" cy="${yOfCo2(hoverCo2Pt.ppm).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${CO2_PPM_COLOR}" stroke-width="2.4"/>`);
      }
      hoverLayer.innerHTML = items.join("");
      hoverLayer.style.display = "";
    }

    const rowsHtml = visible.map((s) => {
      const seg = valueAtMinute(s.effectiveSegments, min);
      const logged = !actualHidden && s.tempSeries?.points?.length
        ? loggedTempAtMinute(s.tempSeries.points, min)
        : null;
      if (!seg && !logged) return "";
      let valText;
      if (logged && seg) {
        valText = `${logged.temp.toFixed(1)}° · set ${seg.temp.toFixed(1)}°`;
      } else if (logged) {
        valText = `${logged.temp.toFixed(1)} °C (actual)`;
      } else {
        valText = `${seg.temp.toFixed(1)} °C`;
      }
      const srcParts = [];
      if (logged) srcParts.push(`Logged ${fmtMinutes(logged.min)}`);
      if (seg) srcParts.push(seg.label);
      return `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch" style="background:${s.color}"></span>${escapeHtml(s.room.name)}</span>
          <span class="st-val">${escapeHtml(valText)}</span>
        </div>
        <div class="st-src">${escapeHtml(srcParts.join(" · "))}</div>
      `;
    }).join("");

    const activeCooling = coolingAtMinute(scheduleCoolingCache, min);
    const scheduledCoolingHtml = activeCooling.map((cw) => `
      <div class="st-row">
        <span class="st-room"><span class="legend-swatch" style="background:${COOLING_COLOR}"></span>Cooling (Scheduled)</span>
        <span class="st-val">${cw.durationMinutes} min</span>
      </div>
      <div class="st-src">${escapeHtml(cw.label)} (${escapeHtml(cw.fullRangeLabel)})</div>
    `).join("");

    const cellPt = loggedCellStateAtMinute(scheduleCellPointsCache, min);
    const activeBypass = cellBypassWindowAtMinute(scheduleActualCoolingCache, min);
    let actualCoolingHtml = "";
    if (cellPt) {
      if (cellPt.bypass) {
        const rangeInfo = activeBypass ? ` · ${activeBypass.fullRangeLabel} (${activeBypass.durationMinutes} min)` : "";
        actualCoolingHtml = `
          <div class="st-row">
            <span class="st-room"><span class="legend-swatch-striped"></span>Cell (Actual)</span>
            <span class="st-val">Bypass (Cooling)</span>
          </div>
          <div class="st-src">Logged ${fmtMinutes(cellPt.min)}${escapeHtml(rangeInfo)}</div>
        `;
      } else {
        actualCoolingHtml = `
          <div class="st-row">
            <span class="st-room"><span class="legend-swatch" style="background:${HEAT_RECOVERY_COLOR}"></span>Cell (Actual)</span>
            <span class="st-val">Heat Recovery</span>
          </div>
          <div class="st-src">Logged ${fmtMinutes(cellPt.min)}</div>
        `;
      }
    }

    const heatingPt = loggedBucketAtMinute(scheduleValloxHeatingPointsCache, min);
    const activeHeating = booleanWindowAtMinute(scheduleValloxHeatingCache, min);
    let valloxHeatingHtml = "";
    if (heatingPt && heatingPt.heating) {
      const rangeInfo = activeHeating ? ` · ${activeHeating.fullRangeLabel} (${activeHeating.durationMinutes} min)` : "";
      valloxHeatingHtml = `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch-striped-red"></span>Vallox Heating</span>
          <span class="st-val">Heating ON</span>
        </div>
        <div class="st-src">Logged ${fmtMinutes(heatingPt.min)}${escapeHtml(rangeInfo)}</div>
      `;
    }

    const fanPt = loggedFanPctAtMinute(scheduleFanPctPointsCache, min);
    let fanPctHtml = "";
    if (fanPt) {
      fanPctHtml = `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch-fan"></span>Fan %</span>
          <span class="st-val">${Math.round(fanPt.pct)}%</span>
        </div>
        <div class="st-src">Logged ${fmtMinutes(fanPt.min)}</div>
      `;
    }

    const co2Pt = loggedCo2AtMinute(scheduleCo2PointsCache, min);
    let co2Html = "";
    if (co2Pt) {
      co2Html = `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch-co2"></span>CO₂</span>
          <span class="st-val">${Math.round(co2Pt.ppm)} ppm</span>
        </div>
        <div class="st-src">Logged ${fmtMinutes(co2Pt.min)}</div>
      `;
    }

    tt.innerHTML = `<div class="st-time">${DAY_LABELS[selectedScheduleDay]} · ${fmtMinutes(min)}</div>${rowsHtml}${fanPctHtml}${co2Html}${scheduledCoolingHtml}${actualCoolingHtml}${valloxHeatingHtml}`;
    tt.classList.remove("hidden");

    const relX = clientX - rect.left;
    const ttW = tt.offsetWidth || 200;
    const placeLeft = relX > rect.width * 0.58;
    const leftPx = placeLeft
      ? Math.max(8, relX - ttW - 14)
      : Math.max(8, Math.min(rect.width - ttW - 8, relX + 14));
    tt.style.left = `${Math.round(leftPx)}px`;
  }

  activeHoverUpdater = updateHover;

  const CHART_TOUCH_THRESHOLD_PX = 10;
  let touchGesture = null;

  wrap.addEventListener("pointerdown", (e) => {
    if (e.pointerType !== "touch") {
      updateHover(e.clientX);
      return;
    }
    touchGesture = {
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      mode: "pending"
    };
  });

  wrap.addEventListener("pointermove", (e) => {
    if (e.pointerType !== "touch") {
      updateHover(e.clientX);
      return;
    }
    if (!touchGesture || touchGesture.pointerId !== e.pointerId) return;
    if (touchGesture.mode === "scroll") return;

    const dx = Math.abs(e.clientX - touchGesture.startX);
    const dy = Math.abs(e.clientY - touchGesture.startY);
    if (touchGesture.mode === "pending") {
      if (dy > CHART_TOUCH_THRESHOLD_PX && dy >= dx) {
        touchGesture.mode = "scroll";
        clearHover();
        return;
      }
      if (dx > CHART_TOUCH_THRESHOLD_PX && dx > dy * 1.2) {
        touchGesture.mode = "scrub";
      } else {
        return;
      }
    }
    if (touchGesture.mode === "scrub") {
      updateHover(e.clientX);
    }
  });

  wrap.addEventListener("pointerup", (e) => {
    if (e.pointerType !== "touch") return;
    if (!touchGesture || touchGesture.pointerId !== e.pointerId) return;
    const g = touchGesture;
    touchGesture = null;
    if (g.mode === "pending" && !isRecentTouchScroll()) {
      const dx = Math.abs(e.clientX - g.startX);
      const dy = Math.abs(e.clientY - g.startY);
      if (Math.hypot(dx, dy) <= CHART_TOUCH_THRESHOLD_PX) {
        updateHover(e.clientX);
      }
    }
  });

  wrap.addEventListener("pointercancel", (e) => {
    if (touchGesture && touchGesture.pointerId === e.pointerId) {
      touchGesture = null;
    }
    clearHover();
  });

  wrap.addEventListener("pointerleave", (e) => {
    if (e.pointerType !== "touch") clearHover();
  });

  document.addEventListener("pointerdown", (e) => {
    if (e.pointerType === "touch" && !wrap.contains(e.target)) {
      clearHover();
    }
  }, { passive: true });

  window.addEventListener("scroll", () => {
    if (isRecentTouchScroll()) clearHover();
  }, { passive: true });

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
