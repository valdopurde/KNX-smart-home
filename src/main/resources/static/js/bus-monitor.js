import { apiPost } from "./api.js";
import { $, escapeHtml, fmtTime, setPill, TEMP_MAX, TEMP_MIN, toast } from "./ui.js";

let telegrams = [];
let logPaused = false;
let valloxEvents = [];
let valloxLogPaused = false;

export function setTelegrams(list, onlyIfEmpty = false) {
  if (onlyIfEmpty && telegrams.length > 0) return;
  telegrams = Array.isArray(list) ? list.slice() : [];
  renderTelegrams();
}

export function pushTelegram(rec) {
  telegrams.unshift(rec);
  if (telegrams.length > 100) telegrams.pop();
  if (!logPaused) renderTelegrams();
}

export function setValloxEvents(list, onlyIfEmpty = false) {
  if (onlyIfEmpty && valloxEvents.length > 0) return;
  valloxEvents = Array.isArray(list) ? list.slice() : [];
  renderValloxEvents();
}

export function pushValloxEvent(rec) {
  valloxEvents.unshift(rec);
  if (valloxEvents.length > 100) valloxEvents.pop();
  if (!valloxLogPaused) renderValloxEvents();
}

export function renderValloxEvents() {
  const log = $("vallox-log");
  if (!log) return;
  if (!valloxEvents.length) {
    log.innerHTML = `<div style="color:#64748b">No Vallox WebSocket events captured yet…</div>`;
    return;
  }
  log.innerHTML = valloxEvents.map((e) => `
    <div class="vx-line">
      <span>${escapeHtml(e.time)}</span>
      <span class="vx-kind-${escapeHtml(e.kind)}">${escapeHtml(e.kind)}</span>
      <span class="vx-cmd">${escapeHtml(e.command || "")}</span>
      <span><strong>${escapeHtml(e.summary || "")}</strong></span>
      <span class="vx-details" style="color:#94a3b8">${escapeHtml(e.details || "")}</span>
    </div>
  `).join("");
}

export function renderTelegrams() {
  const log = $("telegram-log");
  if (!telegrams.length) {
    log.innerHTML = `<div style="color:#64748b">No KNX telegrams captured yet…</div>`;
    return;
  }
  log.innerHTML = telegrams.map((t) => `
    <div class="tg-line">
      <span>${escapeHtml(t.time)}</span>
      <span class="tg-kind-${escapeHtml(t.kind)}">${escapeHtml(t.kind)}</span>
      <span>${escapeHtml(t.source)} → ${escapeHtml(t.destination)}</span>
      <span class="tg-apci">${escapeHtml(t.apci)}</span>
      <span><strong>${escapeHtml(t.decoded || "")}</strong></span>
      <span class="tg-label" style="color:#94a3b8">${escapeHtml(t.label || "")}</span>
    </div>
  `).join("");
}

export function renderGaTable(gas) {
  const tbody = $("ga-table-body");
  tbody.innerHTML = "";
  for (const g of gas) {
    const tr = document.createElement("tr");
    const dpText = g.baosDps && g.baosDps.length ? `DP ${g.baosDps.join(",")}` : "Bus-only";
    tr.innerHTML = `
      <td class="mono"><strong>${g.ga}</strong></td>
      <td title="${escapeHtml(g.notes || "")}">${escapeHtml(g.label)}</td>
      <td>${escapeHtml(g.roomName)}</td>
      <td class="mono">${escapeHtml(g.dpt)} · ${escapeHtml(dpText)}</td>
      <td><strong>${escapeHtml(g.formattedValue || "—")}</strong></td>
      <td class="mono">${escapeHtml(g.lastSource || "—")}</td>
      <td class="mono">${fmtTime(g.updatedAt)}</td>
      <td><div class="ga-actions"></div></td>
    `;
    const actions = tr.querySelector(".ga-actions");
    const isBaos = g.baosDps && g.baosDps.length > 0;
    if (isBaos || g.busReadSafe) {
      const readBtn = document.createElement("button");
      readBtn.className = "small-btn";
      readBtn.textContent = isBaos ? "Refresh" : "Read";
      readBtn.addEventListener("click", async () => {
        try {
          await apiPost("/api/ga/read", { ga: g.ga });
          toast(isBaos ? `Refreshed ${g.ga} via BAOS REST` : `Read requested for ${g.ga}`);
        } catch (e) {
          toast(e.message, "err");
        }
      });
      actions.appendChild(readBtn);
    } else {
      const passiveTag = document.createElement("span");
      passiveTag.className = "pill pill-muted";
      passiveTag.textContent = "Passive";
      passiveTag.setAttribute("data-tooltip", "Bus read disabled to protect Bathroom controller");
      actions.appendChild(passiveTag);
    }

    if (g.writable) {
      if (g.dpt === "1.xxx") {
        const toggleBtn = document.createElement("button");
        toggleBtn.className = "small-btn";
        const nextVal = !(g.value === true);
        toggleBtn.textContent = nextVal ? "Set 1" : "Set 0";
        toggleBtn.addEventListener("click", async () => {
          try {
            await apiPost("/api/ga/write", { ga: g.ga, value: nextVal });
            toast(`Wrote ${g.ga} = ${nextVal ? "1" : "0"}`);
          } catch (e) {
            toast(e.message, "err");
          }
        });
        actions.appendChild(toggleBtn);
      } else {
        const input = document.createElement("input");
        input.type = "number";
        input.step = "0.5";
        input.min = String(TEMP_MIN);
        input.max = String(TEMP_MAX);
        input.className = "inline-input";
        if (typeof g.value === "number") input.value = g.value.toFixed(1);
        const setBtn = document.createElement("button");
        setBtn.className = "small-btn";
        setBtn.textContent = "Set";
        setBtn.addEventListener("click", async () => {
          const num = Number(input.value);
          if (Number.isNaN(num)) return;
          try {
            await apiPost("/api/ga/write", { ga: g.ga, value: num });
            toast(`Wrote ${g.ga} = ${num.toFixed(1)} °C`);
          } catch (e) {
            toast(e.message, "err");
          }
        });
        actions.appendChild(input);
        actions.appendChild(setBtn);
      }
    }

    tbody.appendChild(tr);
  }
}

export function renderBaosInfo(baos, tunnel, vallox = {}) {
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

  const tunnelRows = [
    ["Gateway", `${tunnel.host || "—"}:${tunnel.port || 3671}`],
    ["Channel ID", tunnel.channelId != null ? String(tunnel.channelId) : "—"],
    ["Assigned Tunnel PA", tunnel.tunnelAddress || "—"],
    ["Last Error", tunnel.error || "None"]
  ];
  $("tunnel-info-dl").innerHTML = tunnelRows
    .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
    .join("");

  const valloxDl = $("vallox-info-dl");
  if (valloxDl) {
    const fmtDeg = (v) => (typeof v === "number" ? `${v.toFixed(1)} °C` : "—");
    const isFireplace = Boolean(vallox.fireplaceActive);
    const fansSup = isFireplace ? vallox.fireplaceSupplyFanPct : vallox.extraSupplyFanPct;
    const fansExt = isFireplace ? vallox.fireplaceExtractFanPct : vallox.extraExtractFanPct;
    let plugText = null;
    if (vallox.fireplaceApiManaged) {
      if (vallox.smartPlugError) {
        plugText = `Polling 1m · Error: ${vallox.smartPlugError}`;
      } else if (typeof vallox.smartPlugWatts === "number") {
        plugText = `${vallox.smartPlugWatts.toFixed(1)} W (polling 1m)`;
      } else {
        plugText = "Polling every 1m (> 100W)";
      }
    } else if (typeof vallox.smartPlugWatts === "number") {
      plugText = `${vallox.smartPlugWatts.toFixed(1)} W (idle)`;
    }
    const valloxRows = [
      ["Endpoint", `ws://${vallox.host || "192.168.0.193"}:${vallox.port || 80}/`],
      ["Active Profile", vallox.profile || "—"],
      ["Target Temp", fmtDeg(vallox.targetTempC)],
      ["Cell Mode", vallox.cellStateLabel || "—"],
      ["Post-Heater", vallox.heaterOn === true ? "Heating ON" : (vallox.heaterOn === false ? "Idle" : "—")],
      ["Fan Speed", vallox.fanSpeedPct != null ? `${vallox.fanSpeedPct} %` : "—"],
      ["Outdoor / Supply", `${fmtDeg(vallox.outdoorAirTempC)} / ${fmtDeg(vallox.supplyAirTempC)}`],
      ["Extract / RH", `${fmtDeg(vallox.extractAirTempC)} / ${vallox.rhPct != null ? `${vallox.rhPct} %` : "—"}`],
      ["Cooling Target", fmtDeg(vallox.extraTargetTempC)],
      ["Fans", fansSup != null && fansExt != null
        ? `${fansSup}% sup / ${fansExt}% ext`
        : "—"],
      ...(plugText ? [["Smart Plug", plugText]] : []),
      ["Last Error", vallox.error || "None"]
    ];
    valloxDl.innerHTML = valloxRows
      .map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(String(v))}</dd>`)
      .join("");
  }
}

export function initBusMonitor() {
  $("btn-read-all-ga").addEventListener("click", async () => {
    try {
      await apiPost("/api/ga/read", {});
      toast("Refreshed BAOS REST state (passive bus)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-pause-log").addEventListener("click", () => {
    logPaused = !logPaused;
    $("btn-pause-log").textContent = logPaused ? "Resume" : "Pause";
    if (!logPaused) renderTelegrams();
  });

  $("btn-clear-log").addEventListener("click", () => {
    telegrams = [];
    renderTelegrams();
  });

  $("btn-pause-vallox-log")?.addEventListener("click", () => {
    valloxLogPaused = !valloxLogPaused;
    $("btn-pause-vallox-log").textContent = valloxLogPaused ? "Resume" : "Pause";
    if (!valloxLogPaused) renderValloxEvents();
  });

  $("btn-clear-vallox-log")?.addEventListener("click", () => {
    valloxEvents = [];
    renderValloxEvents();
  });
}
