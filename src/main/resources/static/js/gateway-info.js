import { $, escapeHtml, refreshActiveTooltip, setPill } from "./ui.js";

let lastGatewayInfoSig = null;
let lastTunnelInfoHtml = null;
let lastValloxGeneralHtml = null;

// Estimated floor heating cost coefficient (€ per active room-minute):
// ~0.70 kW average per room zone (~55 m² / 3 rooms at 30 °C supply water) * 105 €/MWh / 60 min
export const HEATING_EUR_PER_MINUTE = 0.001225;

// Hardcoded electricity tariff (€/kWh) for Vallox electric post-heater cost estimates
export const VALLOX_HEATING_EUR_PER_KWH = 0.19783;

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
  const label = typeof curMins === "number" ? `${curMins} min` : "—";
  const costLabel = typeof curMins === "number"
    ? `${(curMins * HEATING_EUR_PER_MINUTE).toFixed(2)} €`
    : "—";
  const prevMonths = previousThreeMonths(curMonth);
  const tooltip = typeof curMins === "number"
    ? prevMonths.map((ym) => `${ym}: ${typeof byMonth[ym] === "number" ? byMonth[ym] : 0} min`).join("\n")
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

export function renderGatewayInfo(baos, tunnel, vallox = {}, shelly = {}, server = {}) {
  const sig = JSON.stringify([baos, tunnel, vallox, shelly, server]);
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
    ["Heating Minutes", heatingLabel, heatingTooltip],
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

  // Server box
  if ($("server-info-dl")) {
    const clientCount = typeof server.clients === "number" ? String(server.clients) : "—";
    const uiHash = typeof server.uiHash === "string" && server.uiHash ? server.uiHash : "—";
    $("server-info-dl").innerHTML =
      `<dt>Clients</dt><dd>${escapeHtml(clientCount)}</dd>` +
      `<dt>UI Build</dt><dd class="mono">${escapeHtml(uiHash)}</dd>`;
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
  const generalItems = [
    { label: "Active Profile", value: vallox.profile || "—" },
    { label: "Cell Mode", value: vallox.cellStateLabel || "—" },
    { label: "Heater Status", value: heaterText, cls: vallox.heaterOn === true ? "is-heat" : "" },
    { label: "Live Fan Speed", value: fmtPct(vallox.fanSpeedPct) },
    { label: "Outdoor Air", value: fmtDeg(vallox.outdoorAirTempC) },
    { label: "Supply Air", value: fmtDeg(vallox.supplyAirTempC) },
    { label: "Extract Air", value: fmtDeg(vallox.extractAirTempC) },
    { label: "Humidity", value: vallox.rhPct != null ? `${vallox.rhPct} % RH` : "—" },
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
