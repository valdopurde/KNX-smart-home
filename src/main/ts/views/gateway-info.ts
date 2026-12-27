import { $, clampPct, escapeHtml, isFiniteNum, setPill } from "../core/dom.ts";
import { formatTimeInZone } from "../core/time.ts";
import { refreshActiveTooltip } from "../core/tooltips.ts";
import {
  formatHeatingMinutesDisplay,
  formatValloxHeatingDisplay,
  renderMonthlyCostChart
} from "./cost-chart.ts";

let lastGatewayInfoSig: string | null = null;
let lastTunnelInfoHtml: string | null = null;
let lastValloxGeneralHtml: string | null = null;
let lastValloxFaultsHtml: string | null = null;

export interface ValloxEfficiencyDisplay {
  label: string;
  tooltip: string;
  cls: string;
  efficiencyPct: number | null;
  supplyEfficiencyPct: number | null;
  exhaustEfficiencyPct: number | null;
}

export function formatValloxHeatExchangerEfficiency(vallox: ValloxState | null | undefined = {}): ValloxEfficiencyDisplay {
  const data: ValloxState = vallox && typeof vallox === "object" ? vallox : {};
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
  const supply = isFiniteNum(data.supplyCellAirTempC)
    ? data.supplyCellAirTempC
    : data.supplyAirTempC;
  const exhaust = data.exhaustAirTempC;

  if (!isFiniteNum(outdoor) || !isFiniteNum(extract) || !isFiniteNum(supply) || !isFiniteNum(exhaust)) {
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

export function formatValloxFilterDisplay(vallox: ValloxState | null | undefined = {}) {
  const data: ValloxState = vallox && typeof vallox === "object" ? vallox : {};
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

  const tooltipLines: string[] = [];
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

export function formatValloxFaultDiagnostics(vallox: ValloxState | null | undefined = {}) {
  const data: ValloxState = vallox && typeof vallox === "object" ? vallox : {};
  const connected = Boolean(data.connected);
  const limpMode = Boolean(data.limpMode);
  const rawFaults = Array.isArray(data.faults) ? data.faults : [];

  const statusRank = (f: ValloxFault): number => {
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

function renderValloxFaultsSection(vallox: ValloxState): void {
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
        const metaParts: string[] = [];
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

export function formatCo2SensorDisplay(co2: Co2SensorState = {}) {
  const hasError = Boolean(co2.error);
  const connected = Boolean(co2.connected);
  let badgeClass: string;
  let badgeText: string;
  if (hasError) {
    badgeClass = "pill-err";
    badgeText = "Offline";
  } else if (connected) {
    badgeClass = "pill-ok hidden";
    badgeText = "Connected";
  } else {
    badgeClass = "pill-muted hidden";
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
    lastReadText = formatTimeInZone(co2.lastReadAt);
  }

  const rows: [string, string][] = [
    ["CO₂", co2Text],
    ["Temperature", tempText],
    ["Humidity", rhText],
    ["Last Read", lastReadText],
    ["Last Error", co2.error || "None"]
  ];

  return { badgeClass, badgeText, rows };
}

export function formatUptime(uptimeSeconds: unknown): string {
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

export interface ServerDisplayRow {
  label: string;
  value: string;
  mono?: boolean;
}

export function formatServerDisplay(server: ServerState | null | undefined = {}): ServerDisplayRow[] {
  const data: ServerState = server && typeof server === "object" ? server : {};
  const endpointText = typeof data.endpoint === "string" && data.endpoint.trim()
    ? data.endpoint.trim()
    : "—";
  const clientCount = typeof data.clients === "number" && Number.isFinite(data.clients)
    ? String(data.clients)
    : "—";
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
      ? `${Math.round(data.freeMemoryMb!)} / ${Math.round(data.totalMemoryMb!)} MB`
      : `${Math.round(data.freeMemoryMb!)} MB`)
    : "—";

  return [
    { label: "Endpoint", value: endpointText },
    { label: "Clients", value: clientCount },
    { label: "CPU Temp", value: cpuTempText },
    { label: "Uptime", value: uptimeText },
    { label: "Free Memory", value: freeMemText }
  ];
}

interface GeneralStatItem {
  label: string;
  value: string;
  tooltip?: string;
  cls?: string;
}

export function renderGatewayInfo(
  baos: BaosRestState,
  tunnel: KnxTunnelState,
  vallox: ValloxState = {},
  shelly: ShellyState = {},
  server: ServerState = {},
  co2: Co2SensorState = {}
): void {
  const sig = JSON.stringify([baos, tunnel, vallox, shelly, server, co2]);
  if (sig === lastGatewayInfoSig) return;
  lastGatewayInfoSig = sig;

  setPill($("info-baos-badge"), baos.connected ? "pill-ok hidden" : "pill-err",
    baos.connected ? "Connected" : "Offline");
  setPill($("info-tunnel-badge"), tunnel.connected ? "pill-ok hidden" : "pill-err",
    tunnel.connected ? "Connected" : "Offline");
  if ($("info-vallox-badge")) {
    setPill($("info-vallox-badge"), vallox.connected ? "pill-ok hidden" : "pill-err",
      vallox.connected ? "Connected" : "Offline");
  }

  const baosRows: [string, string][] = [
    ["Endpoint", baos.host || "—"],
    ["Build", baos.buildVersion || "—"],
    ["Device Time", baos.systemTime || "—"],
    ["Time Mode / TZ", (baos.timeMode || "—") + " / " + (baos.timezone || "—")],
    ["Last Error", baos.error || "None"]
  ];
  const baosDl = $("baos-info-dl");
  if (baosDl) {
    baosDl.innerHTML = baosRows
      .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
      .join("");
  }

  const {
    label: heatingLabel,
    tooltip: heatingTooltip,
    costLabel,
    costTooltip
  } = formatHeatingMinutesDisplay(tunnel);

  const tunnelRows: [string, string, string?][] = [
    ["Gateway", `${tunnel.host || "—"}:${tunnel.port || 3671}`],
    ["Channel ID", tunnel.channelId != null ? String(tunnel.channelId) : "—"],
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
    const tunnelDl = $("tunnel-info-dl");
    if (tunnelDl) tunnelDl.innerHTML = tunnelHtml;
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
      setPill($("info-shelly-badge"), "pill-ok hidden", "Polling 1m");
    } else if (shellyConnected) {
      setPill($("info-shelly-badge"), "pill-ok hidden", "Connected");
    } else {
      setPill($("info-shelly-badge"), "pill-muted hidden", "Idle");
    }
  }
  const shellyDl = $("shelly-info-dl");
  if (shellyDl) {
    let lastPollText = "—";
    if (shelly.lastPollAt) {
      lastPollText = formatTimeInZone(shelly.lastPollAt);
    }
    let statusText: string;
    if (shellyPolling) {
      statusText = `Polling every 1m (> ${shellyThreshold} W)`;
    } else if (shellyError) {
      statusText = "Offline";
    } else if (shellyConnected) {
      statusText = "Connected";
    } else {
      statusText = "Idle";
    }
    const shellyRows: [string, string][] = [
      ["Endpoint", shellyUrl],
      ["Status", statusText],
      ["Power", typeof shellyWatts === "number" ? `${shellyWatts.toFixed(1)} W` : "—"],
      ["Last Poll", lastPollText],
      ["Last Error", shellyError || "None"]
    ];
    shellyDl.innerHTML = shellyRows
      .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
      .join("");
  }

  // CO₂ Sensor box
  const co2Display = formatCo2SensorDisplay(co2);
  if ($("info-co2-badge")) {
    setPill($("info-co2-badge"), co2Display.badgeClass, co2Display.badgeText);
  }
  const co2Dl = $("co2-info-dl");
  if (co2Dl) {
    co2Dl.innerHTML = co2Display.rows
      .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
      .join("");
  }

  // Server box
  const serverDl = $("server-info-dl");
  if (serverDl) {
    serverDl.innerHTML = formatServerDisplay(server)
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

  const fmtDeg = (v: unknown) => (typeof v === "number" ? `${v.toFixed(1)} °C` : "—");
  const fmtPct = (v: unknown) => (typeof v === "number" ? `${v} %` : "—");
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
  const generalItems: GeneralStatItem[] = [
    { label: "Active Profile", value: vallox.profile || "—" },
    { label: "Cell Mode", value: vallox.cellStateLabel || "—" },
    { label: "Cell Efficiency", value: valloxEffLabel, tooltip: valloxEffTooltip, cls: valloxEffCls },
    { label: "Heater Status", value: heaterText, cls: vallox.heaterOn === true ? "is-heat" : "" },
    { label: "Fan Speed", value: fmtPct(vallox.fanSpeedPct) },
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
      extractFan: fmtPct(vallox.homeSpeedPct),
      supplyFan: fmtPct(vallox.homeSpeedPct),
      targetTemp: fmtDeg(vallox.homeTargetTempC)
    },
    {
      title: "Away",
      active: isAwayActive,
      extractFan: fmtPct(vallox.awaySpeedPct),
      supplyFan: fmtPct(vallox.awaySpeedPct),
      targetTemp: fmtDeg(vallox.awayTargetTempC)
    },
    {
      title: "Boost Mode",
      active: isBoost,
      extractFan: fmtPct(vallox.boostSpeedPct),
      supplyFan: fmtPct(vallox.boostSpeedPct),
      targetTemp: fmtDeg(vallox.boostTargetTempC)
    },
    {
      title: "Cooling Profile",
      active: isCooling,
      extractFan: fmtPct(vallox.extraExtractFanPct),
      supplyFan: fmtPct(vallox.extraSupplyFanPct),
      targetTemp: fmtDeg(vallox.extraTargetTempC)
    },
    {
      title: "Fireplace Mode",
      active: isFireplace,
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
