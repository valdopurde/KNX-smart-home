import { $, escapeHtml } from "../core/dom.ts";
import { getZonedParts } from "../core/time.ts";
import { refreshActiveTooltip } from "../core/tooltips.ts";

// Estimated floor heating cost coefficient (€ per active room-minute):
// ~0.70 kW average per room zone (~55 m² / 3 rooms at 30 °C supply water) * 105 €/MWh / 60 min
export const HEATING_EUR_PER_MINUTE = 0.001225;

// Hardcoded electricity tariff (€/kWh) for Vallox electric post-heater cost estimates
export const VALLOX_HEATING_EUR_PER_KWH = 0.19783;

const SHORT_MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

let lastCostChartHtml: string | null = null;

function parseYearMonth(str: unknown): { year: number; month: number } | null {
  const m = typeof str === "string" ? /^(\d{4})-(\d{2})$/.exec(str.trim()) : null;
  if (!m) return null;
  const year = Number(m[1]);
  const month = Number(m[2]);
  if (month < 1 || month > 12) return null;
  return { year, month };
}

function ymIndex(year: number, month: number): number {
  return year * 12 + (month - 1);
}

function formatYearMonthFromIndex(idx: number): string {
  const year = Math.floor(idx / 12);
  const month = (idx % 12) + 1;
  return `${year}-${String(month).padStart(2, "0")}`;
}

function formatMonthAxisLabel(ym: string, includeYear: boolean): string {
  const parsed = parseYearMonth(ym);
  if (!parsed) return ym;
  const mon = SHORT_MONTHS[parsed.month - 1];
  return includeYear ? `${mon} '${String(parsed.year).slice(-2)}` : mon;
}

function niceCostAxis(maxTotalEur: number): { yStep: number; maxEur: number } {
  const target = Math.max(0, Number(maxTotalEur) || 0);
  if (target <= 0) {
    return { yStep: 0.25, maxEur: 1 };
  }
  const rawStep = (target * 1.12) / 4;
  const pow10 = Math.pow(10, Math.floor(Math.log10(rawStep)));
  const norm = rawStep / pow10;
  let niceNorm: number;
  if (norm <= 1) niceNorm = 1;
  else if (norm <= 2) niceNorm = 2;
  else if (norm <= 2.5) niceNorm = 2.5;
  else if (norm <= 5) niceNorm = 5;
  else niceNorm = 10;
  const yStep = Math.max(0.25, niceNorm * pow10);
  return { yStep, maxEur: yStep * 4 };
}

export function formatAxisEur(val: number, yStep: number): string {
  const decimals = yStep < 1 ? 2 : (Math.abs(yStep - Math.round(yStep)) < 1e-9 ? 0 : 1);
  return `${val.toFixed(decimals)} €`;
}

function previousThreeMonths(yearMonthStr: string | null): string[] {
  let year: number;
  let month: number;
  const m = typeof yearMonthStr === "string" ? /^(\d{4})-(\d{2})$/.exec(yearMonthStr.trim()) : null;
  if (m) {
    year = Number(m[1]);
    month = Number(m[2]);
  } else {
    const now = getZonedParts();
    year = now.year;
    month = now.month;
  }
  const out: string[] = [];
  for (let i = 1; i <= 3; i++) {
    let pm = month - i;
    let py = year;
    while (pm <= 0) {
      pm += 12;
      py -= 1;
    }
    out.push(`${py}-${String(pm).padStart(2, "0")}`);
  }
  return out;
}

export function formatHeatingHours(minutes: number): string {
  return `${(minutes / 60).toFixed(1)} h`;
}

export interface HeatingDisplay {
  label: string;
  tooltip: string;
  costLabel: string;
  costTooltip: string;
}

export function formatHeatingMinutesDisplay(tunnel: KnxTunnelState = {}): HeatingDisplay {
  const byMonth: Record<string, number> = tunnel.heatingMinutesByMonth && typeof tunnel.heatingMinutesByMonth === "object"
    ? tunnel.heatingMinutesByMonth
    : {};
  const curMonth = typeof tunnel.heatingMinutesMonth === "string" && tunnel.heatingMinutesMonth
    ? tunnel.heatingMinutesMonth
    : null;
  const curMins = typeof tunnel.heatingMinutesCurrentMonth === "number"
    ? tunnel.heatingMinutesCurrentMonth
    : (curMonth && typeof byMonth[curMonth] === "number" ? byMonth[curMonth] : null);
  const label = typeof curMins === "number" ? formatHeatingHours(curMins) : "—";
  const costLabel = typeof curMins === "number"
    ? `${(curMins * HEATING_EUR_PER_MINUTE).toFixed(2)} €`
    : "—";
  const prevMonths = previousThreeMonths(curMonth);
  const tooltip = typeof curMins === "number"
    ? prevMonths.map((ym) => {
      const m = typeof byMonth[ym] === "number" ? byMonth[ym] : 0;
      return `${ym}: ${formatHeatingHours(m)}`;
    }).join("\n")
    : "";
  const costTooltip = typeof curMins === "number"
    ? prevMonths.map((ym) => {
      const m = typeof byMonth[ym] === "number" ? byMonth[ym] : 0;
      return `${ym}: ${(m * HEATING_EUR_PER_MINUTE).toFixed(2)} €`;
    }).join("\n")
    : "";
  return { label, tooltip, costLabel, costTooltip };
}

export function formatValloxHeatingDisplay(vallox: ValloxState = {}): HeatingDisplay {
  const byMonth: Record<string, number> = vallox.heatingWattMinutesByMonth && typeof vallox.heatingWattMinutesByMonth === "object"
    ? vallox.heatingWattMinutesByMonth
    : {};
  const curMonth = typeof vallox.heatingWattMinutesMonth === "string" && vallox.heatingWattMinutesMonth
    ? vallox.heatingWattMinutesMonth
    : null;
  const curWmin = typeof vallox.heatingWattMinutesCurrentMonth === "number"
    ? vallox.heatingWattMinutesCurrentMonth
    : (curMonth && typeof byMonth[curMonth] === "number" ? byMonth[curMonth] : null);
  const label = typeof curWmin === "number" ? `${(curWmin / 60000).toFixed(2)} kWh` : "—";
  const costLabel = typeof curWmin === "number"
    ? `${((curWmin / 60000) * VALLOX_HEATING_EUR_PER_KWH).toFixed(2)} €`
    : "—";
  const prevMonths = previousThreeMonths(curMonth);
  const tooltip = typeof curWmin === "number"
    ? prevMonths.map((ym) => {
      const w = typeof byMonth[ym] === "number" ? byMonth[ym] : 0;
      return `${ym}: ${(w / 60000).toFixed(2)} kWh`;
    }).join("\n")
    : "";
  const costTooltip = typeof curWmin === "number"
    ? prevMonths.map((ym) => {
      const w = typeof byMonth[ym] === "number" ? byMonth[ym] : 0;
      return `${ym}: ${((w / 60000) * VALLOX_HEATING_EUR_PER_KWH).toFixed(2)} €`;
    }).join("\n")
    : "";
  return { label, tooltip, costLabel, costTooltip };
}

export function buildMonthlyCostSeries(
  tunnel: KnxTunnelState = {},
  vallox: ValloxState = {},
  maxMonths = 12
) {
  const knxByMonth: Record<string, number> = tunnel.heatingMinutesByMonth && typeof tunnel.heatingMinutesByMonth === "object"
    ? tunnel.heatingMinutesByMonth
    : {};
  const valloxByMonth: Record<string, number> = vallox.heatingWattMinutesByMonth && typeof vallox.heatingWattMinutesByMonth === "object"
    ? vallox.heatingWattMinutesByMonth
    : {};

  const parsedCurrent = parseYearMonth(tunnel.heatingMinutesMonth)
    || parseYearMonth(vallox.heatingWattMinutesMonth);
  let currentMonth = parsedCurrent
    ? `${parsedCurrent.year}-${String(parsedCurrent.month).padStart(2, "0")}`
    : null;

  const recordedIndices: number[] = [];
  for (const key of new Set([...Object.keys(knxByMonth), ...Object.keys(valloxByMonth)])) {
    const p = parseYearMonth(key);
    if (p) recordedIndices.push(ymIndex(p.year, p.month));
  }

  let endIdx: number;
  if (parsedCurrent) {
    endIdx = ymIndex(parsedCurrent.year, parsedCurrent.month);
    for (const idx of recordedIndices) {
      if (idx > endIdx) endIdx = idx;
    }
  } else if (recordedIndices.length > 0) {
    endIdx = Math.max(...recordedIndices);
    currentMonth = formatYearMonthFromIndex(endIdx);
  } else {
    const now = getZonedParts();
    endIdx = ymIndex(now.year, now.month);
    currentMonth = formatYearMonthFromIndex(endIdx);
  }

  const limit = Math.max(1, Math.min(24, Number(maxMonths) || 12));
  const minWindow = Math.min(4, limit);
  const earliestRecorded = recordedIndices.length > 0 ? Math.min(...recordedIndices) : endIdx;
  let startIdx = Math.min(earliestRecorded, endIdx - (minWindow - 1));
  if (endIdx - startIdx + 1 > limit) {
    startIdx = endIdx - (limit - 1);
  }

  const years = new Set<number>();
  const rawMonths: string[] = [];
  for (let idx = startIdx; idx <= endIdx; idx++) {
    const ym = formatYearMonthFromIndex(idx);
    years.add(Math.floor(idx / 12));
    rawMonths.push(ym);
  }
  const spansMultipleYears = years.size > 1;

  let maxTotalEur = 0;
  let totalEur = 0;
  const months = rawMonths.map((ym) => {
    const knxMinutes = typeof knxByMonth[ym] === "number" && knxByMonth[ym] > 0 ? knxByMonth[ym] : 0;
    const knxHours = knxMinutes / 60;
    const valloxWattMinutes = typeof valloxByMonth[ym] === "number" && valloxByMonth[ym] > 0 ? valloxByMonth[ym] : 0;
    const knxEur = knxMinutes * HEATING_EUR_PER_MINUTE;
    const valloxKwh = valloxWattMinutes / 60000;
    const valloxEur = valloxKwh * VALLOX_HEATING_EUR_PER_KWH;
    const sumEur = knxEur + valloxEur;
    if (sumEur > maxTotalEur) maxTotalEur = sumEur;
    totalEur += sumEur;
    const tooltip = [
      ym,
      `Total: ${sumEur.toFixed(2)} €`,
      `KNX: ${knxEur.toFixed(2)} € (${formatHeatingHours(knxMinutes)})`,
      `Vallox: ${valloxEur.toFixed(2)} € (${valloxKwh.toFixed(2)} kWh)`
    ].join("\n");
    return {
      ym,
      label: formatMonthAxisLabel(ym, spansMultipleYears),
      knxMinutes,
      knxHours,
      knxEur,
      valloxWattMinutes,
      valloxEur,
      totalEur: sumEur,
      isCurrent: ym === currentMonth,
      tooltip
    };
  });

  const { yStep, maxEur } = niceCostAxis(maxTotalEur);
  return { currentMonth, yStep, maxEur, totalEur, months };
}

export function renderMonthlyCostChart(tunnel: KnxTunnelState, vallox: ValloxState): void {
  const wrap = $("monthly-cost-chart");
  if (!wrap) return;
  const sub = $("cost-chart-sub");
  const series = buildMonthlyCostSeries(tunnel, vallox, 12);

  if (sub) {
    const count = series.months.length;
    sub.textContent = `KNX floor + Vallox post-heater · ${count} mo total: ${series.totalEur.toFixed(2)} €`;
  }

  const width = 720;
  const height = 220;
  const padL = 54;
  const padR = 16;
  const padT = 24;
  const padB = 34;
  const plotW = width - padL - padR;
  const plotH = height - padT - padB;
  const baseY = padT + plotH;

  const toY = (eur: number) => baseY - (Math.max(0, eur) / series.maxEur) * plotH;

  let gridSvg = "";
  for (let i = 0; i <= 4; i++) {
    const val = i * series.yStep;
    const y = toY(val);
    gridSvg += `<line class="chart-grid" x1="${padL}" y1="${y.toFixed(1)}" x2="${width - padR}" y2="${y.toFixed(1)}" />`;
    gridSvg += `<text class="chart-axis-text" x="${padL - 8}" y="${(y + 4).toFixed(1)}" text-anchor="end">${escapeHtml(formatAxisEur(val, series.yStep))}</text>`;
  }

  const count = series.months.length;
  const slotW = plotW / count;
  const barW = Math.max(16, Math.min(54, slotW * 0.54));

  let barsSvg = "";
  for (let i = 0; i < count; i++) {
    const m = series.months[i];
    const slotX = padL + i * slotW;
    const centerX = slotX + slotW / 2;
    const barX = centerX - barW / 2;

    const totalH = (m.totalEur / series.maxEur) * plotH;
    const knxH = (m.knxEur / series.maxEur) * plotH;
    const valloxH = Math.max(0, totalH - knxH);
    const totalTopY = baseY - totalH;
    const knxTopY = baseY - knxH;

    const clipId = `cost-bar-clip-${i}`;
    let barRects = "";
    if (totalH > 0.4) {
      barRects += `<clipPath id="${clipId}"><rect x="${barX.toFixed(1)}" y="${totalTopY.toFixed(1)}" width="${barW.toFixed(1)}" height="${totalH.toFixed(1)}" /></clipPath>`;
      barRects += `<g clip-path="url(#${clipId})">`;
      if (knxH > 0.2) {
        barRects += `<rect class="cost-bar-knx" x="${barX.toFixed(1)}" y="${knxTopY.toFixed(1)}" width="${barW.toFixed(1)}" height="${knxH.toFixed(1)}" />`;
      }
      if (valloxH > 0.2) {
        barRects += `<rect class="cost-bar-vallox" x="${barX.toFixed(1)}" y="${totalTopY.toFixed(1)}" width="${barW.toFixed(1)}" height="${valloxH.toFixed(1)}" />`;
      }
      barRects += "</g>";
    }

    const valLabel = m.totalEur > 0 ? `${m.totalEur.toFixed(2)} €` : "0 €";
    const valY = Math.max(12, totalTopY - 6);
    const valCls = m.totalEur > 0 ? "cost-bar-val" : "cost-bar-val is-zero";
    const monthCls = m.isCurrent ? "chart-axis-text cost-axis-month is-current" : "chart-axis-text cost-axis-month";
    const ariaLabel = `${m.ym}: ${m.totalEur.toFixed(2)} € total (KNX ${m.knxEur.toFixed(2)} €, Vallox ${m.valloxEur.toFixed(2)} €)`;

    barsSvg += `
      <g class="cost-bar-group" tabindex="0" role="img" data-tooltip="${escapeHtml(m.tooltip)}" aria-label="${escapeHtml(ariaLabel)}">
        <rect class="cost-bar-hit" x="${slotX.toFixed(1)}" y="${padT}" width="${slotW.toFixed(1)}" height="${plotH + padB - 4}" />
        ${barRects}
        <text class="${valCls}" x="${centerX.toFixed(1)}" y="${valY.toFixed(1)}" text-anchor="middle">${escapeHtml(valLabel)}</text>
        <text class="${monthCls}" x="${centerX.toFixed(1)}" y="${(baseY + 20).toFixed(1)}" text-anchor="middle">${escapeHtml(m.label)}</text>
      </g>
    `;
  }

  const chartHtml = `<svg class="cost-chart-svg" viewBox="0 0 ${width} ${height}" preserveAspectRatio="xMidYMid meet" role="group" aria-label="Estimated monthly heating cost chart">${gridSvg}${barsSvg}</svg>`;
  if (chartHtml !== lastCostChartHtml) {
    lastCostChartHtml = chartHtml;
    wrap.innerHTML = chartHtml;
    refreshActiveTooltip();
  }
}
