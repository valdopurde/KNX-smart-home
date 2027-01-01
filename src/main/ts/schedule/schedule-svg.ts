import { escapeHtml } from "../core/dom.ts";
import {
  areaPathFromSegments,
  fmtMinutes,
  polylinePathFromPoints,
  splitSegmentsAtMinute,
  stepPathFromSegments,
  valueAtMinute,
  type BooleanLogWindow,
  type BuiltRoomSchedule,
  type Co2Series,
  type FanPctSeries,
  type FinetuneControlCutoff,
  type RoomTempSeries
} from "./schedule-data.ts";

export const VALLOX_TARGET_COLOR = "var(--chart-vallox-target)";
export const ACTUAL_COOLING_COLOR = "var(--chart-actual-cooling)";
export const VALLOX_HEATING_COLOR = "var(--chart-vallox-heating)";
export const FAN_PCT_COLOR = "var(--chart-fan)";
export const CO2_PPM_COLOR = "var(--co2-chart)";
export const HEAT_RECOVERY_COLOR = "var(--chart-heat-recovery)";
export const FINETUNE_COLOR = "var(--finetune)";

export interface ScheduleSeriesItem extends BuiltRoomSchedule {
  tempSeries: RoomTempSeries;
  color: string;
  hidden: boolean;
  finetuneCutoff?: FinetuneControlCutoff | null;
}

export interface ScheduleScale {
  W: number;
  H: number;
  padL: number;
  padR: number;
  padT: number;
  padB: number;
  plotW: number;
  plotH: number;
  showTempAxis: boolean;
  yMin: number;
  yMax: number;
  xOf: (min: number) => number;
  yOf: (temp: number) => number;
  showFanAxis: boolean;
  fanAxisX: number;
  pctMin: number;
  pctMax: number;
  pctStep: number;
  yOfPct?: (pct: number) => number;
  showCo2Axis: boolean;
  co2AxisX: number;
  co2Min: number;
  co2Max: number;
  co2Step: number;
  yOfCo2?: (ppm: number) => number;
}

export function renderDefsSvg(series: readonly ScheduleSeriesItem[]): string {
  const parts: string[] = ["<defs>"];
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
  return parts.join("");
}

export function renderGridLinesSvg(scale: ScheduleScale): string {
  const {
    W, H, padL, padR, padT, plotH,
    showTempAxis, yMin, yMax, xOf, yOf,
    showFanAxis, fanAxisX, pctMin, pctMax, pctStep, yOfPct,
    showCo2Axis, co2AxisX, co2Min, co2Max, co2Step, yOfCo2
  } = scale;
  const parts: string[] = [];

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
  return parts.join("");
}

export function renderGridSvg(scale: ScheduleScale, series: readonly ScheduleSeriesItem[]): string[] {
  return [renderDefsSvg(series), renderGridLinesSvg(scale)];
}

function renderStripedBandsSvg(
  parts: string[],
  windows: readonly BooleanLogWindow[],
  patternId: string,
  color: string,
  padT: number,
  plotH: number,
  xOf: (min: number) => number,
  bottomBarOffset = 4
): void {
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

export interface RenderSeriesOptions {
  scale: ScheduleScale;
  visibleSeries: readonly ScheduleSeriesItem[];
  actualBypassWindows: readonly BooleanLogWindow[];
  actualCoolingHidden: boolean;
  valloxHeatingWindows: readonly BooleanLogWindow[];
  valloxHeatingHidden: boolean;
  actualHidden: boolean;
  fanPctSeries: FanPctSeries;
  fanPctHidden: boolean;
  co2Series: Co2Series;
  co2Hidden: boolean;
}

export function renderBandsLayerSvg({
  scale,
  actualBypassWindows,
  actualCoolingHidden,
  valloxHeatingWindows,
  valloxHeatingHidden
}: {
  scale: ScheduleScale;
  actualBypassWindows: readonly BooleanLogWindow[];
  actualCoolingHidden: boolean;
  valloxHeatingWindows: readonly BooleanLogWindow[];
  valloxHeatingHidden: boolean;
}): string {
  const { padT, plotH, xOf } = scale;
  const parts: string[] = [];
  if (!actualCoolingHidden && actualBypassWindows.length > 0) {
    renderStripedBandsSvg(parts, actualBypassWindows, "pat-actual-cooling", ACTUAL_COOLING_COLOR, padT, plotH, xOf, 4);
  }
  if (!valloxHeatingHidden && valloxHeatingWindows.length > 0) {
    renderStripedBandsSvg(parts, valloxHeatingWindows, "pat-vallox-heating", VALLOX_HEATING_COLOR, padT, plotH, xOf, 8);
  }
  return parts.join("");
}

export function renderSchedulesAndCutoffsSvg(
  scale: ScheduleScale,
  visibleSeries: readonly ScheduleSeriesItem[],
  isEmpty = false
): { schedulesHtml: string; cutoffsHtml: string } {
  const { W, H, padL, padR, padT, plotH, xOf, yOf } = scale;
  if (isEmpty) {
    return {
      schedulesHtml: `<text class="chart-axis-text" x="${W / 2}" y="${H / 2}" text-anchor="middle">No schedule data visible</text>`,
      cutoffsHtml: ""
    };
  }
  const parts: string[] = [];
  const cutoffOverlays: string[] = [];

  for (const s of visibleSeries) {
    const cutoff = s.finetuneCutoff || null;
    if (s.effectiveSegments.length > 0) {
      const dashAttr = s.timerCount === 0 ? ` stroke-dasharray="6 4"` : "";
      if (cutoff) {
        const { before, after } = splitSegmentsAtMinute(s.effectiveSegments, cutoff.min);
        if (before.length > 0) {
          parts.push(`<path d="${areaPathFromSegments(before, xOf, yOf, padT + plotH)}" fill="url(#grad-${escapeHtml(s.room.id)})"/>`);
          if (s.effectiveSegments !== s.scheduledSegments) {
            const { before: schedBefore } = splitSegmentsAtMinute(s.scheduledSegments, cutoff.min);
            if (schedBefore.length > 0) {
              parts.push(`<path d="${stepPathFromSegments(schedBefore, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="1.5" stroke-dasharray="4 4" opacity="0.45"/>`);
            }
          }
          parts.push(`<path d="${stepPathFromSegments(before, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.5" stroke-linejoin="round" stroke-linecap="round"${dashAttr}/>`);
        }
        if (after.length > 0) {
          let ghostD = stepPathFromSegments(after, xOf, yOf);
          if (before.length > 0) {
            const prevTemp = before[before.length - 1].temp;
            if (Math.abs(prevTemp - after[0].temp) > 1e-6) {
              ghostD = `M ${xOf(cutoff.min).toFixed(1)} ${yOf(prevTemp).toFixed(1)} L ${ghostD.slice(2)}`;
            }
          }
          parts.push(`<path class="chart-finetune-ghost" d="${ghostD}" fill="none" stroke="${s.color}" stroke-width="1.8" stroke-dasharray="4 4" stroke-linejoin="round" stroke-linecap="round" opacity="0.42"/>`);
        }
        for (const ev of s.transitions) {
          const postAttr = ev.min >= cutoff.min ? ` opacity="0.35"` : "";
          parts.push(`<circle cx="${xOf(ev.min).toFixed(1)}" cy="${yOf(ev.temp).toFixed(1)}" r="3.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.5"${postAttr}/>`);
        }
        const cutoffSeg = valueAtMinute(s.effectiveSegments, cutoff.min);
        if (cutoffSeg) {
          const cxNum = xOf(cutoff.min);
          const cyNum = yOf(cutoffSeg.temp);
          const cx = cxNum.toFixed(1);
          const cy = cyNum.toFixed(1);
          const barY1 = Math.max(padT, cyNum - 10).toFixed(1);
          const barY2 = Math.min(padT + plotH, cyNum + 10).toFixed(1);
          const tagPrefix = cutoff.isSkip ? "SKIP" : "STOP";
          const tagText = `${tagPrefix} ${cutoff.timeLabel}`;
          const pillW = Math.round(tagText.length * 6.4 + 12);
          const pillH = 16;
          const minPillX = padL + 2;
          const maxPillX = Math.max(minPillX, W - padR - pillW - 2);
          const rawPillX = cxNum + 8 + pillW <= W - padR - 2 ? cxNum + 8 : cxNum - 8 - pillW;
          const pillX = Math.max(minPillX, Math.min(maxPillX, rawPillX));
          const minPillY = padT + 2;
          const maxPillY = Math.max(minPillY, padT + plotH - pillH - 2);
          const rawPillY = cyNum - pillH - 5 >= minPillY ? cyNum - pillH - 5 : cyNum + 6;
          const pillY = Math.max(minPillY, Math.min(maxPillY, rawPillY));
          const dotFill = cutoff.triggered ? FINETUNE_COLOR : "var(--bg-elev)";
          const dotCls = cutoff.triggered ? "chart-finetune-dot is-triggered" : "chart-finetune-dot";
          cutoffOverlays.push(
            `<g class="chart-finetune-cutoff" data-cutoff-min="${cutoff.min}">`
            + `<line class="chart-finetune-stop-bar" x1="${cx}" y1="${barY1}" x2="${cx}" y2="${barY2}"/>`
            + `<circle class="${dotCls}" cx="${cx}" cy="${cy}" r="4.5" fill="${dotFill}" stroke="${FINETUNE_COLOR}" stroke-width="2"/>`
            + `<rect class="chart-finetune-pill" x="${pillX.toFixed(1)}" y="${pillY.toFixed(1)}" width="${pillW}" height="${pillH}"/>`
            + `<text class="chart-finetune-tag" x="${(pillX + pillW / 2).toFixed(1)}" y="${(pillY + 11.5).toFixed(1)}" text-anchor="middle">${escapeHtml(tagText)}</text>`
            + `</g>`
          );
        }
      } else {
        parts.push(`<path d="${areaPathFromSegments(s.effectiveSegments, xOf, yOf, padT + plotH)}" fill="url(#grad-${escapeHtml(s.room.id)})"/>`);
        if (s.effectiveSegments !== s.scheduledSegments) {
          parts.push(`<path d="${stepPathFromSegments(s.scheduledSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="1.5" stroke-dasharray="4 4" opacity="0.45"/>`);
        }
        parts.push(`<path d="${stepPathFromSegments(s.effectiveSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.5" stroke-linejoin="round" stroke-linecap="round"${dashAttr}/>`);
        for (const ev of s.transitions) {
          parts.push(`<circle cx="${xOf(ev.min).toFixed(1)}" cy="${yOf(ev.temp).toFixed(1)}" r="3.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.5"/>`);
        }
      }
    }
  }

  return {
    schedulesHtml: parts.join(""),
    cutoffsHtml: cutoffOverlays.join("")
  };
}

export function renderReadingsLayerSvg(
  scale: ScheduleScale,
  visibleSeries: readonly ScheduleSeriesItem[],
  actualHidden: boolean
): string {
  if (actualHidden) return "";
  const { xOf, yOf } = scale;
  const parts: string[] = [];
  for (const s of visibleSeries) {
    if (!s.tempSeries?.runs?.length) continue;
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
  return parts.join("");
}

export function renderFanLayerSvg(
  scale: ScheduleScale,
  fanPctSeries: FanPctSeries,
  fanPctHidden: boolean
): string {
  const { xOf, yOfPct } = scale;
  if (fanPctHidden || !yOfPct || !(fanPctSeries?.runs?.length)) return "";
  const parts: string[] = [];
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
  return parts.join("");
}

export function renderCo2LayerSvg(
  scale: ScheduleScale,
  co2Series: Co2Series,
  co2Hidden: boolean
): string {
  const { xOf, yOfCo2 } = scale;
  if (co2Hidden || !yOfCo2 || !(co2Series?.runs?.length)) return "";
  const parts: string[] = [];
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
  return parts.join("");
}

export function renderSeriesSvg({
  scale,
  visibleSeries,
  actualBypassWindows,
  actualCoolingHidden,
  valloxHeatingWindows,
  valloxHeatingHidden,
  actualHidden,
  fanPctSeries,
  fanPctHidden,
  co2Series,
  co2Hidden
}: RenderSeriesOptions): string[] {
  const hasVisibleFan = !fanPctHidden && (fanPctSeries?.runs?.length || 0) > 0;
  const hasVisibleCo2 = !co2Hidden && (co2Series?.runs?.length || 0) > 0;
  const hasVisibleOverlays = (!actualCoolingHidden && actualBypassWindows.length > 0)
    || (!valloxHeatingHidden && valloxHeatingWindows.length > 0)
    || hasVisibleFan
    || hasVisibleCo2;
  const isEmpty = !visibleSeries.length && !hasVisibleOverlays;
  const { schedulesHtml, cutoffsHtml } = renderSchedulesAndCutoffsSvg(scale, visibleSeries, isEmpty);
  return [
    renderBandsLayerSvg({ scale, actualBypassWindows, actualCoolingHidden, valloxHeatingWindows, valloxHeatingHidden }),
    schedulesHtml,
    renderReadingsLayerSvg(scale, visibleSeries, actualHidden),
    renderFanLayerSvg(scale, fanPctSeries, fanPctHidden),
    renderCo2LayerSvg(scale, co2Series, co2Hidden),
    cutoffsHtml
  ].filter(Boolean);
}

export function renderNowMarkerSvg(
  scale: ScheduleScale | null,
  visibleSeries: readonly ScheduleSeriesItem[],
  isToday: boolean,
  curMin: number
): string {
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
      const dimmed = Boolean(s.finetuneCutoff && curMin >= s.finetuneCutoff.min);
      const opacityAttr = dimmed ? ` opacity="0.45"` : "";
      parts.push(`<circle cx="${nowX}" cy="${yOf(seg.temp).toFixed(1)}" r="4.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="2"${opacityAttr}/>`);
    }
  }
  return parts.join("");
}
