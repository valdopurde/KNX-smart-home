import { $, escapeHtml, refreshActiveTooltip, setPill } from "./ui.js";

let lastGatewayInfoSig = null;
let lastTunnelInfoHtml = null;
let lastValloxGeneralHtml = null;
let lastValloxFaultsHtml = null;
let lastCostChartHtml = null;

// Estimated floor heating cost coefficient (€ per active room-minute):
// ~0.70 kW average per room zone (~55 m² / 3 rooms at 30 °C supply water) * 105 €/MWh / 60 min
export const HEATING_EUR_PER_MINUTE = 0.001225;

// Hardcoded electricity tariff (€/kWh) for Vallox electric post-heater cost estimates
export const VALLOX_HEATING_EUR_PER_KWH = 0.19783;

const SHORT_MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

function parseYearMonth(str) {
  const m = typeof str === "string" ? /^(\d{4})-(\d{2})$/.exec(str.trim()) : null;
  if (!m) return null;
  const year = Number(m[1]);
  const month = Number(m[2]);
  if (month < 1 || month > 12) return null;
  return { year, month };
}

function ymIndex(year, month) {
  return year * 12 + (month - 1);
}

function formatYearMonthFromIndex(idx) {
  const year = Math.floor(idx / 12);
  const month = (idx % 12) + 1;
  return `${year}-${String(month).padStart(2, "0")}`;
}

function formatMonthAxisLabel(ym, includeYear) {
  const parsed = parseYearMonth(ym);
  if (!parsed) return ym;
  const mon = SHORT_MONTHS[parsed.month - 1];
  return includeYear ? `${mon} '${String(parsed.year).slice(-2)}` : mon;
}

function niceCostAxis(maxTotalEur) {
  const target = Math.max(0, Number(maxTotalEur) || 0);
  if (target <= 0) {
    return { yStep: 0.25, maxEur: 1 };
  }
  const rawStep = (target * 1.12) / 4;
  const pow10 = Math.pow(10, Math.floor(Math.log10(rawStep)));
  const norm = rawStep / pow10;
  let niceNorm;
  if (norm <= 1) niceNorm = 1;
  else if (norm <= 2) niceNorm = 2;
  else if (norm <= 2.5) niceNorm = 2.5;
  else if (norm <= 5) niceNorm = 5;
  else niceNorm = 10;
  const yStep = Math.max(0.25, niceNorm * pow10);
  return { yStep, maxEur: yStep * 4 };
}

export function formatAxisEur(val, yStep) {
  const decimals = yStep < 1 ? 2 : (Math.abs(yStep - Math.round(yStep)) < 1e-9 ? 0 : 1);
  return `${val.toFixed(decimals)} €`;
}

function previousThreeMonths(yearMonthStr) {
  let year;
  let month;
  const m = typeof yearMonthStr === "string" ? /^(\d{4})-(\d{2})$/.exec(yearMonthStr.trim()) : null;
  if (m) {
    year = Number(m[1]);
    month = Number(m[2]);
  } else {
    const now = new Date();
    year = now.getFullYear();
    month = now.getMonth() + 1;
  }
  const out = [];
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

export function formatHeatingHours(minutes) {
  return `${(minutes / 60).toFixed(1)} h`;
}

export function formatHeatingMinutesDisplay(tunnel = {}) {
  const byMonth = tunnel.heatingMinutesByMonth && typeof tunnel.heatingMinutesByMonth === "object"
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

export function formatValloxHeatingDisplay(vallox = {}) {
  const byMonth = vallox.heatingWattMinutesByMonth && typeof vallox.heatingWattMinutesByMonth === "object"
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

export function formatValloxHeatExchangerEfficiency(vallox = {}) {
  const data = vallox && typeof vallox === "object" ? vallox : {};
  const isBypass = data.cellState === 2
    || (typeof data.cellStateLabel === "string" && data.cellStateLabel.trim().toLowerCase() === "bypass");
  if (isBypass) {
    return {
      label: "—",
      tooltip: "",
      cls: "",
      efficiencyPct: null,
      supplyEfficiencyPct: null,
      exhaustEfficiencyPct: null
    };
  }

  const outdoor = data.outdoorAirTempC;
  const extract = data.extractAirTempC;
  const supply = typeof data.supplyCellAirTempC === "number" && Number.isFinite(data.supplyCellAirTempC)
    ? data.supplyCellAirTempC
    : data.supplyAirTempC;
  const exhaust = data.exhaustAirTempC;

  if (![outdoor, extract, supply, exhaust].every((v) => typeof v === "number" && Number.isFinite(v))) {
    return {
      label: "—",
      tooltip: "",
      cls: "",
      efficiencyPct: null,
      supplyEfficiencyPct: null,
      exhaustEfficiencyPct: null
    };
  }

  const deltaT = extract - outdoor;
  if (Math.abs(deltaT) < 1.0) {
    return {
      label: "—",
      tooltip: "",
      cls: "",
      efficiencyPct: null,
      supplyEfficiencyPct: null,
      exhaustEfficiencyPct: null
    };
  }

  const clampPct = (v) => Math.max(0, Math.min(100, v));
  const supplyEfficiencyPct = clampPct(((supply - outdoor) / deltaT) * 100);
  const exhaustEfficiencyPct = clampPct(((extract - exhaust) / deltaT) * 100);
  const efficiencyPct = (supplyEfficiencyPct + exhaustEfficiencyPct) / 2;
  const roundedEfficiencyPct = Number(efficiencyPct.toFixed(1));
  const cls = roundedEfficiencyPct >= 80
    ? "is-eff-good"
    : roundedEfficiencyPct >= 75
      ? "is-eff-warn"
      : "is-eff-low";

  return {
    label: `${efficiencyPct.toFixed(1)} %`,
    tooltip: `Supply Efficiency: ${supplyEfficiencyPct.toFixed(1)} %\nExhaust Efficiency: ${exhaustEfficiencyPct.toFixed(1)} %`,
    cls,
    efficiencyPct,
    supplyEfficiencyPct,
    exhaustEfficiencyPct
  };
}

export function formatValloxFilterDisplay(vallox = {}) {
  const data = vallox && typeof vallox === "object" ? vallox : {};
  const changedDate = typeof data.filterChangedDate === "string" && data.filterChangedDate.trim()
    ? data.filterChangedDate.trim()
    : null;
  const nextDate = typeof data.filterNextChangeDate === "string" && data.filterNextChangeDate.trim()
    ? data.filterNextChangeDate.trim()
    : null;
  const intervalDays = typeof data.filterChangeIntervalDays === "number" && data.filterChangeIntervalDays > 0
    ? data.filterChangeIntervalDays
    : null;
  const remainingDays = typeof data.remainingFilterDays === "number" && Number.isFinite(data.remainingFilterDays)
    ? data.remainingFilterDays
    : null;
  const hasFilterData = Boolean(changedDate || nextDate || intervalDays != null);

  if (!hasFilterData) {
    return { label: "—", tooltip: "", cls: "" };
  }

  const tooltipLines = [];
  if (changedDate) tooltipLines.push(`Last changed: ${changedDate}`);
  if (nextDate) tooltipLines.push(`Next change: ${nextDate}`);
  if (intervalDays != null) tooltipLines.push(`Interval: ${intervalDays} days`);
  const tooltip = tooltipLines.join("\n");

  if (data.filterReminderEnabled === false) {
    return { label: "Reminder off", tooltip, cls: "" };
  }
  if (data.filterChangeDue === true) {
    return { label: "Change due", tooltip, cls: "is-warn" };
  }
  if (remainingDays != null) {
    return {
      label: `${remainingDays} ${remainingDays === 1 ? "day" : "days"}`,
      tooltip,
      cls: ""
    };
  }
  return { label: nextDate || "—", tooltip, cls: "" };
}

export function formatValloxFaultDiagnostics(vallox = {}) {
  const data = vallox && typeof vallox === "object" ? vallox : {};
  const connected = Boolean(data.connected);
  const limpMode = Boolean(data.limpMode);
  const rawFaults = Array.isArray(data.faults) ? data.faults : [];

  const statusRank = (f) => {
    if (f.active === true || f.status === 1) return 0;
    if (f.status === 0) return 1;
    return 2;
  };

  const items = rawFaults
    .map((f, idx) => {
      const code = typeof f?.code === "number" ? f.code : 0;
      const active = f?.active === true || f?.status === 1;
      const solved = f?.solved === true || f?.status === 2;
      const severe = f?.severe === true || f?.severity === 1;
      const statusLabel = typeof f?.statusLabel === "string" && f.statusLabel
        ? f.statusLabel
        : (active ? "Active" : (solved ? "Solved" : "Not active"));
      const severityLabel = typeof f?.severityLabel === "string" && f.severityLabel
        ? f.severityLabel
        : (severe ? "Severe" : "Mild");
      const message = typeof f?.message === "string" && f.message
        ? f.message
        : `Fault code ${code}`;
      const statusClass = active ? "pill-err" : (solved ? "pill-muted" : "pill-heat");
      const severityClass = severe ? "pill-err" : "pill-muted";
      return {
        slot: typeof f?.slot === "number" ? f.slot : idx,
        code,
        message,
        severityLabel,
        severityClass,
        severe,
        statusLabel,
        statusClass,
        active,
        solved,
        count: typeof f?.count === "number" && Number.isFinite(f.count) ? f.count : null,
        firstDate: typeof f?.firstDate === "string" && f.firstDate ? f.firstDate : null,
        lastDate: typeof f?.lastDate === "string" && f.lastDate ? f.lastDate : null,
        _rank: statusRank(f || {})
      };
    })
    .sort((a, b) => a._rank - b._rank || a.slot - b.slot)
    .map(({ _rank, ...rest }) => rest);

  const activeCount = items.filter((f) => f.active).length;
  const hasActiveFault = Boolean(data.hasActiveFault) || limpMode || activeCount > 0;
  return {
    connected,
    limpMode,
    hasActiveFault,
    activeCount,
    items
  };
}

function renderValloxFaultsSection(vallox) {
  const el = $("vallox-faults-section");
  if (!el) return;
  const diag = formatValloxFaultDiagnostics(vallox);

  let html = "";
  if (!diag.connected && !diag.limpMode && diag.items.length === 0) {
    html = '<div class="vallox-faults-empty">Unavailable while Vallox is offline.</div>';
  } else if (!diag.limpMode && diag.items.length === 0) {
    html = '<div class="vallox-faults-ok"><span class="pill pill-ok">OK</span><span>No active or recorded faults</span></div>';
  } else {
    if (diag.limpMode) {
      html += `
        <div class="vallox-faults-limp">
          <span class="pill pill-err">Critical Fault</span>
          <span>Unit is in limp mode (critical safety fault active).</span>
        </div>
      `;
    }
    if (diag.items.length > 0) {
      const listHtml = diag.items.map((f) => {
        const metaParts = [];
        if (f.count != null) metaParts.push(`Occurrences: ${f.count}`);
        if (f.firstDate) metaParts.push(`First: ${f.firstDate}`);
        if (f.lastDate) metaParts.push(`Latest: ${f.lastDate}`);
        const itemCls = f.active
          ? "vallox-fault-item is-active"
          : (f.solved ? "vallox-fault-item is-solved" : "vallox-fault-item");
        return `
          <div class="${itemCls}">
            <div class="vallox-fault-head">
              <div class="vallox-fault-title-wrap">
                <span class="vallox-fault-title">${escapeHtml(f.message)}</span>
                <span class="vallox-fault-code mono">#${escapeHtml(String(f.code))}</span>
              </div>
              <div class="vallox-fault-pills">
                <span class="pill ${f.severityClass}">${escapeHtml(f.severityLabel)}</span>
                <span class="pill ${f.statusClass}">${escapeHtml(f.statusLabel)}</span>
              </div>
            </div>
            ${metaParts.length > 0 ? `<div class="vallox-fault-meta mono">${escapeHtml(metaParts.join(" · "))}</div>` : ""}
          </div>
        `;
      }).join("");
      html += `<div class="vallox-fault-list">${listHtml}</div>`;
    }
  }

  if (html !== lastValloxFaultsHtml) {
    lastValloxFaultsHtml = html;
    el.innerHTML = html;
  }
}

export function buildMonthlyCostSeries(tunnel = {}, vallox = {}, maxMonths = 12) {
  const knxByMonth = tunnel.heatingMinutesByMonth && typeof tunnel.heatingMinutesByMonth === "object"
    ? tunnel.heatingMinutesByMonth
    : {};
  const valloxByMonth = vallox.heatingWattMinutesByMonth && typeof vallox.heatingWattMinutesByMonth === "object"
    ? vallox.heatingWattMinutesByMonth
    : {};

  const parsedCurrent = parseYearMonth(tunnel.heatingMinutesMonth)
    || parseYearMonth(vallox.heatingWattMinutesMonth);
  let currentMonth = parsedCurrent
    ? `${parsedCurrent.year}-${String(parsedCurrent.month).padStart(2, "0")}`
    : null;

  const recordedIndices = [];
  for (const key of new Set([...Object.keys(knxByMonth), ...Object.keys(valloxByMonth)])) {
    const p = parseYearMonth(key);
    if (p) recordedIndices.push(ymIndex(p.year, p.month));
  }

  let endIdx;
  if (parsedCurrent) {
    endIdx = ymIndex(parsedCurrent.year, parsedCurrent.month);
    for (const idx of recordedIndices) {
      if (idx > endIdx) endIdx = idx;
    }
  } else if (recordedIndices.length > 0) {
    endIdx = Math.max(...recordedIndices);
    currentMonth = formatYearMonthFromIndex(endIdx);
  } else {
    const now = new Date();
    endIdx = ymIndex(now.getFullYear(), now.getMonth() + 1);
    currentMonth = formatYearMonthFromIndex(endIdx);
  }

  const limit = Math.max(1, Math.min(24, Number(maxMonths) || 12));
  const minWindow = Math.min(4, limit);
  const earliestRecorded = recordedIndices.length > 0 ? Math.min(...recordedIndices) : endIdx;
  let startIdx = Math.min(earliestRecorded, endIdx - (minWindow - 1));
  if (endIdx - startIdx + 1 > limit) {
    startIdx = endIdx - (limit - 1);
  }

  const years = new Set();
  const rawMonths = [];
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

function renderMonthlyCostChart(tunnel, vallox) {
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

  const toY = (eur) => baseY - (Math.max(0, eur) / series.maxEur) * plotH;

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

export function formatCo2SensorDisplay(co2 = {}) {
  const hasError = Boolean(co2.error);
  const connected = Boolean(co2.connected);
  let badgeClass;
  let badgeText;
  if (hasError) {
    badgeClass = "pill-err";
    badgeText = "Offline";
  } else if (connected) {
    badgeClass = "pill-ok";
    badgeText = "Connected";
  } else {
    badgeClass = "pill-muted";
    badgeText = "Waiting";
  }

  const co2Text = typeof co2.co2Ppm === "number" && Number.isFinite(co2.co2Ppm)
    ? `${co2.co2Ppm.toFixed(1)} ppm`
    : "—";
  const tempText = typeof co2.tempC === "number" && Number.isFinite(co2.tempC)
    ? `${co2.tempC.toFixed(2)} °C`
    : "—";
  const rhText = typeof co2.rhPct === "number" && Number.isFinite(co2.rhPct)
    ? `${co2.rhPct.toFixed(1)} %`
    : "—";

  let lastReadText = "—";
  if (co2.lastReadAt) {
    const d = new Date(co2.lastReadAt);
    lastReadText = Number.isNaN(d.getTime())
      ? String(co2.lastReadAt)
      : d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
  }

  const rows = [
    ["Sensor", co2.source || "—"],
    ["CO₂", co2Text],
    ["Temperature", tempText],
    ["Humidity", rhText],
    ["Last Read", lastReadText],
    ["Last Error", co2.error || "None"]
  ];

  return { badgeClass, badgeText, rows };
}

export function formatUptime(uptimeSeconds) {
  if (typeof uptimeSeconds !== "number" || !Number.isFinite(uptimeSeconds) || uptimeSeconds < 0) {
    return "—";
  }
  const totalSec = Math.floor(uptimeSeconds);
  const days = Math.floor(totalSec / 86400);
  const hours = Math.floor((totalSec % 86400) / 3600);
  const minutes = Math.floor((totalSec % 3600) / 60);
  const seconds = totalSec % 60;
  if (days > 0) return `${days}d ${hours}h ${minutes}m`;
  if (hours > 0) return `${hours}h ${minutes}m`;
  if (minutes > 0) return `${minutes}m`;
  return `${seconds}s`;
}

export function formatServerDisplay(server = {}) {
  const data = server && typeof server === "object" ? server : {};
  const clientCount = typeof data.clients === "number" && Number.isFinite(data.clients)
    ? String(data.clients)
    : "—";
  const uiHash = typeof data.uiHash === "string" && data.uiHash ? data.uiHash : "—";
  const cpuTempText = typeof data.cpuTempC === "number" && Number.isFinite(data.cpuTempC)
    ? `${data.cpuTempC.toFixed(1)} °C`
    : "—";
  const uptimeText = formatUptime(data.uptimeSeconds);
  const hasFreeMem = typeof data.freeMemoryMb === "number"
    && Number.isFinite(data.freeMemoryMb)
    && data.freeMemoryMb >= 0;
  const hasTotalMem = typeof data.totalMemoryMb === "number"
    && Number.isFinite(data.totalMemoryMb)
    && data.totalMemoryMb > 0;
  const freeMemText = hasFreeMem
    ? (hasTotalMem
      ? `${Math.round(data.freeMemoryMb)} / ${Math.round(data.totalMemoryMb)} MB`
      : `${Math.round(data.freeMemoryMb)} MB`)
    : "—";

  return [
    { label: "Clients", value: clientCount },
    { label: "UI Build", value: uiHash, mono: true },
    { label: "CPU Temp", value: cpuTempText },
    { label: "Uptime", value: uptimeText },
    { label: "Free Memory", value: freeMemText }
  ];
}

export function renderGatewayInfo(baos, tunnel, vallox = {}, shelly = {}, server = {}, co2 = {}) {
  const sig = JSON.stringify([baos, tunnel, vallox, shelly, server, co2]);
  if (sig === lastGatewayInfoSig) return;
  lastGatewayInfoSig = sig;

  setPill($("info-baos-badge"), baos.connected ? "pill-ok" : "pill-err",
    baos.connected ? "Connected" : "Offline");
  setPill($("info-tunnel-badge"), tunnel.connected ? "pill-ok" : "pill-err",
    tunnel.connected ? "Connected" : "Offline");
  if ($("info-vallox-badge")) {
    setPill($("info-vallox-badge"), vallox.connected ? "pill-ok" : "pill-err",
      vallox.connected ? "Connected" : "Offline");
  }

  const baosRows = [
    ["Endpoint", baos.host || "—"],
    ["Device", baos.deviceName || "—"],
    ["Build", baos.buildVersion || "—"],
    ["KNX Bus State", baos.busConnected === true ? "Connected" : (baos.busConnected === false ? "Disconnected" : "—")],
    ["Datapoints", baos.configuredDatapoints != null ? `${baos.configuredDatapoints} / ${baos.maxDatapoints}` : "—"],
    ["Device Time", baos.systemTime || "—"],
    ["Time Mode / TZ", (baos.timeMode || "—") + " / " + (baos.timezone || "—")],
    ["Last Error", baos.error || "None"]
  ];
  $("baos-info-dl").innerHTML = baosRows
    .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
    .join("");

  const {
    label: heatingLabel,
    tooltip: heatingTooltip,
    costLabel,
    costTooltip
  } = formatHeatingMinutesDisplay(tunnel);

  const tunnelRows = [
    ["Gateway", `${tunnel.host || "—"}:${tunnel.port || 3671}`],
    ["Channel ID", tunnel.channelId != null ? String(tunnel.channelId) : "—"],
    ["Assigned Tunnel PA", tunnel.tunnelAddress || "—"],
    ["Heating Hours", heatingLabel, heatingTooltip],
    ["Estimated Cost", costLabel, costTooltip],
    ["Last Error", tunnel.error || "None"]
  ];
  const tunnelHtml = tunnelRows
    .map(([k, v, tooltip]) => tooltip
      ? `<dt>${escapeHtml(k)}</dt><dd><span class="time-hover" tabindex="0" data-tooltip="${escapeHtml(tooltip)}" aria-label="${escapeHtml(`${v} (${tooltip.replace(/\n/g, ", ")})`)}">${escapeHtml(String(v))}</span></dd>`
      : `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
    .join("");
  if (tunnelHtml !== lastTunnelInfoHtml) {
    lastTunnelInfoHtml = tunnelHtml;
    $("tunnel-info-dl").innerHTML = tunnelHtml;
    refreshActiveTooltip();
  }

  renderMonthlyCostChart(tunnel, vallox);

  const isCooling = (vallox.extraTimerMinutes || 0) > 0;
  const isBoost = !isCooling && (Boolean(vallox.boostActive) || (vallox.boostTimerMinutes || 0) > 0);
  const isFireplace = !isCooling && !isBoost && Boolean(vallox.fireplaceActive);

  // Shelly Smart Plug box (always displayed)
  const shellyUrl = shelly.url || vallox.smartPlugUrl || "—";
  const shellyWatts = typeof shelly.watts === "number"
    ? shelly.watts
    : (typeof vallox.smartPlugWatts === "number" ? vallox.smartPlugWatts : null);
  const shellyError = shelly.error ?? vallox.smartPlugError ?? null;
  const shellyConnected = Boolean(shelly.connected);
  const shellyPolling = Boolean(shelly.polling) || isFireplace;
  const shellyThreshold = typeof shelly.thresholdWatts === "number" ? shelly.thresholdWatts : 100;

  if ($("info-shelly-badge")) {
    if (shellyError) {
      setPill($("info-shelly-badge"), "pill-err", "Offline");
    } else if (shellyPolling) {
      setPill($("info-shelly-badge"), "pill-ok", "Polling 1m");
    } else if (shellyConnected) {
      setPill($("info-shelly-badge"), "pill-ok", "Connected");
    } else {
      setPill($("info-shelly-badge"), "pill-muted", "Idle");
    }
  }
  if ($("shelly-info-dl")) {
    let lastPollText = "—";
    if (shelly.lastPollAt) {
      const d = new Date(shelly.lastPollAt);
      lastPollText = Number.isNaN(d.getTime())
        ? String(shelly.lastPollAt)
        : d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
    }
    let statusText;
    if (shellyPolling) {
      statusText = `Polling every 1m (> ${shellyThreshold} W)`;
    } else if (shellyError) {
      statusText = "Offline";
    } else if (shellyConnected) {
      statusText = "Connected";
    } else {
      statusText = "Idle";
    }
    const shellyRows = [
      ["Endpoint", shellyUrl],
      ["Status", statusText],
      ["Power", typeof shellyWatts === "number" ? `${shellyWatts.toFixed(1)} W` : "—"],
      ["Last Poll", lastPollText],
      ["Last Error", shellyError || "None"]
    ];
    $("shelly-info-dl").innerHTML = shellyRows
      .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
      .join("");
  }

  // CO₂ Sensor box
  const co2Display = formatCo2SensorDisplay(co2);
  if ($("info-co2-badge")) {
    setPill($("info-co2-badge"), co2Display.badgeClass, co2Display.badgeText);
  }
  if ($("co2-info-dl")) {
    $("co2-info-dl").innerHTML = co2Display.rows
      .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
      .join("");
  }

  // Server box
  if ($("server-info-dl")) {
    $("server-info-dl").innerHTML = formatServerDisplay(server)
      .map(({ label, value, mono }) =>
        `<dt>${escapeHtml(label)}</dt><dd${mono ? ' class="mono"' : ""}>${escapeHtml(String(value))}</dd>`)
      .join("");
  }

  const valloxEndpoint = $("info-vallox-endpoint");
  if (valloxEndpoint) {
    valloxEndpoint.textContent = vallox.host ? `ws://${vallox.host}:${vallox.port || 80}/` : "—";
  }

  const valloxGeneralEl = $("vallox-general-grid");
  const valloxModesEl = $("vallox-modes-grid");
  if (!valloxGeneralEl || !valloxModesEl) return;

  const fmtDeg = (v) => (typeof v === "number" ? `${v.toFixed(1)} °C` : "—");
  const fmtPct = (v) => (typeof v === "number" ? `${v} %` : "—");
  const isAwayBase = vallox.state === 1;
  const isHomeActive = !isCooling && !isBoost && !isFireplace && vallox.state === 0;
  const isAwayActive = !isCooling && !isBoost && !isFireplace && isAwayBase;

  const heaterWatts = typeof vallox.estimatedHeaterWatts === "number" ? vallox.estimatedHeaterWatts : null;
  const heaterText = vallox.heaterOn === true
    ? (heaterWatts != null && heaterWatts > 0 ? `Heating ON (~${heaterWatts} W)` : "Heating ON")
    : (vallox.heaterOn === false ? "Idle" : "—");
  const {
    label: valloxHeatingLabel,
    tooltip: valloxHeatingTooltip,
    costLabel: valloxCostLabel,
    costTooltip: valloxCostTooltip
  } = formatValloxHeatingDisplay(vallox);
  const {
    label: valloxEffLabel,
    tooltip: valloxEffTooltip,
    cls: valloxEffCls
  } = formatValloxHeatExchangerEfficiency(vallox);
  const {
    label: valloxFilterLabel,
    tooltip: valloxFilterTooltip,
    cls: valloxFilterCls
  } = formatValloxFilterDisplay(vallox);
  const generalItems = [
    { label: "Active Profile", value: vallox.profile || "—" },
    { label: "Cell Mode", value: vallox.cellStateLabel || "—" },
    { label: "Heat Exchanger Efficiency", value: valloxEffLabel, tooltip: valloxEffTooltip, cls: valloxEffCls },
    { label: "Heater Status", value: heaterText, cls: vallox.heaterOn === true ? "is-heat" : "" },
    { label: "Live Fan Speed", value: fmtPct(vallox.fanSpeedPct) },
    { label: "Outdoor Air", value: fmtDeg(vallox.outdoorAirTempC) },
    { label: "Supply Air", value: fmtDeg(vallox.supplyAirTempC) },
    { label: "Extract Air", value: fmtDeg(vallox.extractAirTempC) },
    { label: "Humidity", value: vallox.rhPct != null ? `${vallox.rhPct} % RH` : "—" },
    { label: "Filter", value: valloxFilterLabel, tooltip: valloxFilterTooltip, cls: valloxFilterCls },
    { label: "Heating Energy", value: valloxHeatingLabel, tooltip: valloxHeatingTooltip },
    { label: "Estimated Cost", value: valloxCostLabel, tooltip: valloxCostTooltip },
    ...(vallox.error ? [{ label: "Last Error", value: vallox.error, cls: "is-err" }] : [])
  ];
  const valloxGeneralHtml = generalItems
    .map((item) => {
      const valHtml = item.tooltip
        ? `<span class="time-hover" tabindex="0" data-tooltip="${escapeHtml(item.tooltip)}" aria-label="${escapeHtml(`${item.value} (${item.tooltip.replace(/\n/g, ", ")})`)}">${escapeHtml(String(item.value))}</span>`
        : escapeHtml(String(item.value));
      return `
      <div class="vallox-stat">
        <div class="vallox-stat-label">${escapeHtml(item.label)}</div>
        <div class="vallox-stat-val ${item.cls || ""}">${valHtml}</div>
      </div>
    `;
    })
    .join("");
  if (valloxGeneralHtml !== lastValloxGeneralHtml) {
    lastValloxGeneralHtml = valloxGeneralHtml;
    valloxGeneralEl.innerHTML = valloxGeneralHtml;
    refreshActiveTooltip();
  }

  renderValloxFaultsSection(vallox);

  const fpTargetBase = isAwayBase ? vallox.awayTargetTempC : vallox.homeTargetTempC;
  const fpTargetLabel = typeof fpTargetBase === "number"
    ? `${fpTargetBase.toFixed(1)} °C (${isAwayBase ? "Away" : "Home"})`
    : "—";

  const modes = [
    {
      title: "Home",
      active: isHomeActive,
      badge: isHomeActive ? "Active" : null,
      badgeCls: "pill-ok",
      extractFan: fmtPct(vallox.homeSpeedPct),
      supplyFan: fmtPct(vallox.homeSpeedPct),
      targetTemp: fmtDeg(vallox.homeTargetTempC)
    },
    {
      title: "Away",
      active: isAwayActive,
      badge: isAwayActive ? "Active" : null,
      badgeCls: "pill-away",
      extractFan: fmtPct(vallox.awaySpeedPct),
      supplyFan: fmtPct(vallox.awaySpeedPct),
      targetTemp: fmtDeg(vallox.awayTargetTempC)
    },
    {
      title: "Boost Mode",
      active: isBoost,
      badge: isBoost
        ? (vallox.boostIndefinite || vallox.boostTimerMinutes === 65535
          ? "Active"
          : `Active · ${vallox.boostTimerMinutes}m`)
        : null,
      badgeCls: "pill-boost",
      extractFan: fmtPct(vallox.boostSpeedPct),
      supplyFan: fmtPct(vallox.boostSpeedPct),
      targetTemp: fmtDeg(vallox.boostTargetTempC)
    },
    {
      title: "Cooling Profile",
      active: isCooling,
      badge: isCooling
        ? (vallox.extraIndefinite || vallox.extraTimerMinutes === 65535
          ? "Active"
          : `Active · ${vallox.extraTimerMinutes}m`)
        : null,
      badgeCls: "pill-cool",
      extractFan: fmtPct(vallox.extraExtractFanPct),
      supplyFan: fmtPct(vallox.extraSupplyFanPct),
      targetTemp: fmtDeg(vallox.extraTargetTempC)
    },
    {
      title: "Fireplace Mode",
      active: isFireplace,
      badge: isFireplace ? (vallox.profile || "Active") : null,
      badgeCls: "pill-heat",
      extractFan: fmtPct(vallox.fireplaceExtractFanPct),
      supplyFan: fmtPct(vallox.fireplaceSupplyFanPct),
      targetTemp: fpTargetLabel
    }
  ];

  valloxModesEl.innerHTML = modes
    .map((m) => `
      <div class="vallox-mode-card ${m.active ? "is-active" : ""}">
        <div class="vallox-mode-head">
          <span class="vallox-mode-title">${escapeHtml(m.title)}</span>
          ${m.badge ? `<span class="pill ${m.badgeCls}">${escapeHtml(m.badge)}</span>` : ""}
        </div>
        <dl class="vallox-mode-kv">
          <dt>Extract Fan</dt><dd>${escapeHtml(m.extractFan)}</dd>
          <dt>Supply Fan</dt><dd>${escapeHtml(m.supplyFan)}</dd>
          <dt>Target Temp</dt><dd>${escapeHtml(m.targetTemp)}</dd>
        </dl>
      </div>
    `)
    .join("");
}
