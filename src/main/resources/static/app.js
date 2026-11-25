(() => {
  "use strict";

  let state = null;
  let telegrams = [];
  let logPaused = false;
  let sseLost = false;
  let lastTimersJson = null;
  const activeSliders = new Set();
  const TEMP_MIN = 18.0;
  const TEMP_MAX = 26.0;

  const $ = (id) => document.getElementById(id);

  // Theme initialization
  const savedTheme = localStorage.getItem("knx-theme") || "dark";
  document.documentElement.setAttribute("data-theme", savedTheme);

  $("btn-theme").addEventListener("click", () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    localStorage.setItem("knx-theme", next);
  });

  // Tabs
  document.querySelectorAll(".tab").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll(".tab").forEach((b) => {
        b.classList.remove("active");
        b.setAttribute("aria-selected", "false");
      });
      document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
      btn.classList.add("active");
      btn.setAttribute("aria-selected", "true");
      $("tab-" + btn.dataset.tab).classList.add("active");
    });
  });

  // Toast helper
  function toast(message, type = "ok") {
    const container = $("toast-container");
    const el = document.createElement("div");
    el.className = `toast toast-${type}`;
    el.textContent = message;
    container.appendChild(el);
    setTimeout(() => el.remove(), type === "err" ? 4500 : 2400);
  }

  async function apiPost(url, body) {
    const resp = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body || {})
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok || data.ok === false) {
      throw new Error(data.error || `HTTP ${resp.status}`);
    }
    return data;
  }

  async function apiPut(url, body) {
    const resp = await fetch(url, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body || {})
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok || data.ok === false) {
      throw new Error(data.error || `HTTP ${resp.status}`);
    }
    return data;
  }

  async function apiDelete(url) {
    const resp = await fetch(url, { method: "DELETE" });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok || data.ok === false) {
      throw new Error(data.error || `HTTP ${resp.status}`);
    }
    return data;
  }

  // Top-level controls
  $("btn-refresh").addEventListener("click", async () => {
    try {
      await apiPost("/api/ga/read", {});
      toast("Refreshed BAOS REST state");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-read-all-ga").addEventListener("click", async () => {
    try {
      await apiPost("/api/ga/read", {});
      toast("Refreshed BAOS REST state (passive bus)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-vent-home").addEventListener("click", async () => {
    try {
      await apiPost("/api/apartment/ventilation", { home: true });
      toast("Ventilation set to Home (5/0/3)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-vent-away").addEventListener("click", async () => {
    try {
      await apiPost("/api/apartment/ventilation", { home: false });
      toast("Ventilation set to Away (5/0/3)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-comfort-on").addEventListener("click", async () => {
    try {
      await apiPost("/api/apartment/comfort", { on: true });
      toast("All Rooms set to Home (5/0/2)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-comfort-off").addEventListener("click", async () => {
    try {
      await apiPost("/api/apartment/comfort", { on: false });
      toast("All Rooms set to Away (5/0/2)");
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

  // Formatters
  function fmtTemp(v) {
    return typeof v === "number" ? v.toFixed(1) : "—";
  }

  function fmtTime(iso) {
    if (!iso) return "—";
    try {
      return new Date(iso).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
    } catch {
      return iso;
    }
  }

  function fmtRelativeTime(iso) {
    if (!iso) return "—";
    const ts = new Date(iso).getTime();
    if (Number.isNaN(ts)) return "—";
    const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
    if (diffSec === 0) {
      return "now";
    }
    if (diffSec < 60) {
      return `${diffSec} sec ago`;
    }
    const mins = Math.floor(diffSec / 60);
    if (mins < 60) {
      return mins === 1 ? "1 min ago" : `${mins} mins ago`;
    }
    const hrs = Math.floor(mins / 60);
    if (hrs < 24) {
      return hrs === 1 ? "1 hr ago" : `${hrs} hrs ago`;
    }
    const days = Math.floor(hrs / 24);
    return days === 1 ? "1 day ago" : `${days} days ago`;
  }

  function refreshRelativeTimes() {
    document.querySelectorAll(".room-card").forEach((card) => {
      const el = card.querySelector('[data-field="updated"]');
      if (el) {
        el.textContent = "Updated " + fmtRelativeTime(card.dataset.updatedAt);
      }
    });
  }

  function updateConnectionBadges() {
    const baos = state?.connections?.baosRest || {};
    const tunnel = state?.connections?.knxTunnel || {};
    const baosOk = !sseLost && Boolean(baos.connected);
    const knxOk = !sseLost && Boolean(tunnel.connected);
    setPill($("badge-baos"), baosOk ? "pill-ok" : "pill-err", `<span class="dot"></span>BAOS REST`);
    setPill($("badge-knx"), knxOk ? "pill-ok" : "pill-err", `<span class="dot"></span>KNX Bus`);
  }

  function setPill(el, cls, html) {
    el.className = "pill " + cls;
    el.innerHTML = html;
  }

  // Render full state
  function renderState(s) {
    state = s;
    const baos = s.connections?.baosRest || {};
    const tunnel = s.connections?.knxTunnel || {};

    $("badge-demo").classList.toggle("hidden", s.mode !== "demo");
    updateConnectionBadges();

    renderApartment(s.apartment || {});
    renderRooms(s.rooms || []);
    renderScheduleChart(s.rooms || [], s.timers || []);
    renderTimers(s.timers || []);
    renderGaTable(s.groupAddresses || []);
    renderBaosInfo(baos, tunnel);
  }

  function renderApartment(apt) {
    if (apt.title) {
      $("app-title").textContent = apt.title;
      document.title = apt.title;
    }

    // Ventilation
    const ventPill = $("vent-status-pill");
    if (apt.ventilationHome === true) {
      setPill(ventPill, "pill-ok", "Home");
    } else if (apt.ventilationHome === false) {
      setPill(ventPill, "pill-away", "Away");
    } else {
      setPill(ventPill, "pill-muted", "Unknown");
    }
    $("btn-vent-home").className = "seg-btn" + (apt.ventilationHome === true ? " active-home" : "");
    $("btn-vent-away").className = "seg-btn" + (apt.ventilationHome === false ? " active-away" : "");

    // All Rooms (Comfort 5/0/2 + per-room mixed state check)
    const comfortPill = $("comfort-status-pill");
    const roomsKnown = apt.roomsKnownCount || 0;
    const roomsMixed = roomsKnown > 0 && !apt.allRoomsHome && !apt.allRoomsAway;
    let allRoomsState = null; // true = Home, false = Away, null = Mixed/Unknown
    if (roomsMixed) {
      setPill(comfortPill, "pill-muted", "Mixed");
    } else if (apt.allRoomsHome) {
      allRoomsState = true;
      setPill(comfortPill, "pill-ok", "Home");
    } else if (apt.allRoomsAway) {
      allRoomsState = false;
      setPill(comfortPill, "pill-away", "Away");
    } else if (apt.comfortMode === true) {
      allRoomsState = true;
      setPill(comfortPill, "pill-ok", "Home");
    } else if (apt.comfortMode === false) {
      allRoomsState = false;
      setPill(comfortPill, "pill-away", "Away");
    } else {
      setPill(comfortPill, "pill-muted", "Unknown");
    }
    $("btn-comfort-on").className = "seg-btn" + (allRoomsState === true ? " active-home" : "");
    $("btn-comfort-off").className = "seg-btn" + (allRoomsState === false ? " active-away" : "");
  }

  function renderRooms(rooms) {
    const grid = $("rooms-grid");
    for (const room of rooms) {
      let card = grid.querySelector(`[data-room="${room.id}"]`);
      if (!card) {
        card = createRoomCard(room);
        grid.appendChild(card);
      }
      updateRoomCard(card, room);
    }
  }

  function createRoomCard(room) {
    const card = document.createElement("article");
    card.className = "card room-card";
    card.dataset.room = room.id;

    const floorHtml = room.hasFloorSensor ? `
      <div class="temp-box floor-box">
        <div class="temp-label">
          <span>Floor</span>
        </div>
        <div class="temp-val"><span data-field="floorTemp">—</span><span class="unit">°C</span></div>
      </div>
    ` : "";

    card.innerHTML = `
      <div class="card-head" style="margin-bottom:0">
        <div>
          <div class="room-title">
            <h3 data-field="roomName">${escapeHtml(room.name)}</h3>
          </div>
        </div>
        <span data-field="heatingPill" class="pill pill-idle">—</span>
      </div>

      <div class="segmented" role="group" aria-label="${escapeHtml(room.name)} Away or Home">
        <button class="seg-btn" data-action="home">Home</button>
        <button class="seg-btn" data-action="away">Away</button>
      </div>

      <div class="temps-row ${room.hasFloorSensor ? "dual" : ""}">
        <div class="temp-box">
          <div class="temp-label">
            <span>Air</span>
          </div>
          <div class="temp-val"><span data-field="airTemp">—</span><span class="unit">°C</span></div>
        </div>
        ${floorHtml}
      </div>

      <div class="setpoint-box">
        <div class="setpoint-head">
          <span class="temp-label">Target</span>
        </div>
        <div class="setpoint-controls">
          <button class="step-btn" data-action="step-down" aria-label="Decrease setpoint">−</button>
          <div class="setpoint-display">
            <div class="setpoint-num"><span data-field="setpoint">—</span> °C</div>
          </div>
          <button class="step-btn" data-action="step-up" aria-label="Increase setpoint">+</button>
        </div>
        <input class="sp-slider" type="range" min="18" max="26" step="0.5" value="21" data-field="slider" aria-label="${escapeHtml(room.name)} temperature setpoint">
        <div class="slider-ticks"><span>18°</span><span>22°</span><span>26°</span></div>
      </div>

      <div class="room-meta">
        <span data-field="updated">Updated —</span>
      </div>
    `;

    card.querySelector('[data-action="home"]').addEventListener("click", () => sendRoomMode(room.id, true));
    card.querySelector('[data-action="away"]').addEventListener("click", () => sendRoomMode(room.id, false));

    card.querySelector('[data-action="step-down"]').addEventListener("click", () => stepSetpoint(room.id, -0.5));
    card.querySelector('[data-action="step-up"]').addEventListener("click", () => stepSetpoint(room.id, 0.5));

    const slider = card.querySelector('[data-field="slider"]');
    slider.addEventListener("pointerdown", () => activeSliders.add(room.id));
    slider.addEventListener("touchstart", () => activeSliders.add(room.id), { passive: true });
    slider.addEventListener("input", () => {
      activeSliders.add(room.id);
      card.querySelector('[data-field="setpoint"]').textContent = Number(slider.value).toFixed(1);
    });
    slider.addEventListener("change", () => {
      activeSliders.delete(room.id);
      sendRoomSetpoint(room.id, Number(slider.value));
    });

    return card;
  }

  function updateRoomCard(card, room) {
    card.querySelector('[data-field="roomName"]').textContent = room.name;

    const isHeating = room.heating === true;
    card.classList.toggle("heating-on", isHeating);

    const heatPill = card.querySelector('[data-field="heatingPill"]');
    if (room.heating === true) {
      setPill(heatPill, "pill-heat", "🔥 Heating ON");
    } else if (room.heating === false) {
      setPill(heatPill, "pill-idle", "Idle");
    } else {
      setPill(heatPill, "pill-muted", "Valve —");
    }

    const homeBtn = card.querySelector('[data-action="home"]');
    const awayBtn = card.querySelector('[data-action="away"]');
    homeBtn.className = "seg-btn" + (room.home === true ? " active-home" : "");
    awayBtn.className = "seg-btn" + (room.home === false ? " active-away" : "");

    card.querySelector('[data-field="airTemp"]').textContent = fmtTemp(room.airTemp);
    if (room.hasFloorSensor) {
      card.querySelector('[data-field="floorTemp"]').textContent = fmtTemp(room.floorTemp);
    }

    if (!activeSliders.has(room.id)) {
      card.querySelector('[data-field="setpoint"]').textContent = fmtTemp(room.setpoint);
      if (typeof room.setpoint === "number") {
        const slider = card.querySelector('[data-field="slider"]');
        slider.value = Math.min(TEMP_MAX, Math.max(TEMP_MIN, room.setpoint));
      }
    }

    const nextUpdated = room.updatedAt || "";
    if (card.dataset.updatedAt !== nextUpdated) {
      card.dataset.updatedAt = nextUpdated;
      card.querySelector('[data-field="updated"]').textContent = "Updated " + fmtRelativeTime(room.updatedAt);
    }
  }

  async function sendRoomMode(roomId, home) {
    try {
      await apiPost(`/api/rooms/${roomId}/mode`, { home });
      toast(`${roomId} set to ${home ? "Home" : "Away"}`);
    } catch (e) {
      toast(e.message, "err");
    }
  }

  async function sendRoomSetpoint(roomId, value) {
    const rounded = Math.round(value * 10) / 10;
    try {
      await apiPost(`/api/rooms/${roomId}/setpoint`, { value: rounded });
      toast(`${roomId} setpoint -> ${rounded.toFixed(1)} °C`);
    } catch (e) {
      toast(e.message, "err");
    }
  }

  function stepSetpoint(roomId, delta) {
    if (!state) return;
    const room = (state.rooms || []).find((r) => r.id === roomId);
    const current = typeof room?.setpoint === "number" ? room.setpoint : 21.0;
    const next = Math.min(TEMP_MAX, Math.max(TEMP_MIN, Math.round((current + delta) * 2) / 2));
    sendRoomSetpoint(roomId, next);
  }

  // Group Address table
  function renderGaTable(gas) {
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

  // Telegram stream
  function renderTelegrams() {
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

  // BAOS gateway info
  function renderBaosInfo(baos, tunnel) {
    setPill($("info-baos-badge"), baos.connected ? "pill-ok" : "pill-err",
      baos.connected ? "Connected" : "Offline");
    setPill($("info-tunnel-badge"), tunnel.connected ? "pill-ok" : "pill-err",
      tunnel.connected ? "Connected" : "Offline");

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
  }

  // --- Timers Management ---
  const ALL_DAYS = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];
  const DAY_LABELS = { mon: "Mon", tue: "Tue", wed: "Wed", thu: "Thu", fri: "Fri", sat: "Sat", sun: "Sun" };
  let pendingDeleteTimer = null;
  let editingTimerId = null;
  let addTimerRoomId = "vannituba";
  let addTimerBoolValue = true;

  function renderTimers(timers) {
    $("timers-tab-count").textContent = String(timers.length);
    const serialized = JSON.stringify(timers);
    if (serialized === lastTimersJson) {
      return;
    }
    lastTimersJson = serialized;

    const tbody = $("timers-table-body");
    tbody.innerHTML = "";
    if (!timers.length) {
      tbody.innerHTML = `<tr><td colspan="7" style="color:var(--text-muted)">No timers configured on BAOS 777. Click "+ Add Timer" to create one.</td></tr>`;
      return;
    }

    for (const t of timers) {
      const tr = document.createElement("tr");
      if (!t.enabled) tr.classList.add("timer-row-disabled");

      const targetText = t.roomName
        ? `${t.roomName} · ${t.targetLabel}`
        : (t.targetLabel || "—");
      const gaSuffix = t.targetGa ? ` <span class="mono" style="color:var(--text-muted)">(${escapeHtml(t.targetGa)})</span>` : "";

      const timeText = t.timeFormatted || "—";
      const fullTimeTitle = (t.timeFormatted && typeof t.second === "number")
        ? `${t.timeFormatted}:${String(t.second).padStart(2, "0")}`
        : timeText;

      tr.innerHTML = `
        <td>
          <label class="switch" title="${t.enabled ? "Disable timer" : "Enable timer"}">
            <input type="checkbox" ${t.enabled ? "checked" : ""} aria-label="Toggle timer ${escapeHtml(t.description || t.id)}">
            <span class="switch-track"></span>
          </label>
        </td>
        <td><strong>${escapeHtml(t.description || "Timer #" + t.id)}</strong></td>
        <td>${escapeHtml(targetText)}${gaSuffix}</td>
        <td class="mono"><strong>${escapeHtml(t.formattedValue || String(t.targetValue ?? "—"))}</strong></td>
        <td class="mono"><span class="time-hover" tabindex="0" data-tooltip="${escapeHtml(fullTimeTitle)}" aria-label="${escapeHtml(fullTimeTitle)}">${escapeHtml(timeText)}</span></td>
        <td>${renderDayChips(t.daysOfWeek || [])}</td>
        <td>
          <div class="ga-actions">
            <button type="button" class="small-btn" data-action="edit">Edit</button>
            <button type="button" class="small-btn btn-danger" data-action="delete">Delete</button>
          </div>
        </td>
      `;

      const toggle = tr.querySelector('input[type="checkbox"]');
      toggle.addEventListener("change", async () => {
        const nextEnabled = toggle.checked;
        toggle.disabled = true;
        try {
          await apiPost(`/api/timers/${t.id}/enabled`, { enabled: nextEnabled });
          toast(`Timer "${t.description || t.id}" ${nextEnabled ? "enabled" : "disabled"}`);
        } catch (e) {
          toggle.checked = !nextEnabled;
          toast(e.message, "err");
        } finally {
          toggle.disabled = false;
        }
      });

      tr.querySelector('[data-action="edit"]').addEventListener("click", () => {
        openEditTimerModal(t);
      });

      tr.querySelector('[data-action="delete"]').addEventListener("click", () => {
        openDeleteTimerModal(t);
      });

      tbody.appendChild(tr);
    }
  }

  function renderDayChips(days) {
    const set = new Set(days.map((d) => String(d).toLowerCase()));
    if (set.size === 7) {
      return `<span class="day-chip on">Every day</span>`;
    }
    if (set.size === 5 && ["mon", "tue", "wed", "thu", "fri"].every((d) => set.has(d))) {
      return `<span class="day-chip on">Weekdays</span>`;
    }
    if (set.size === 2 && set.has("sat") && set.has("sun")) {
      return `<span class="day-chip on">Weekends</span>`;
    }
    if (set.size === 0) {
      return `<span class="day-chip">—</span>`;
    }
    return `<div class="day-chips">${ALL_DAYS.filter((d) => set.has(d))
      .map((d) => `<span class="day-chip on">${DAY_LABELS[d]}</span>`)
      .join("")}</div>`;
  }

  function getTimerTargets() {
    if (state && Array.isArray(state.timerTargets) && state.timerTargets.length) {
      return state.timerTargets;
    }
    return [
      { roomId: "vannituba", name: "Vannituba", englishName: "Bathroom", datapoints: [{ dpId: 5, ga: "5/1/7", label: "Temperature Setpoint", dpt: "9.001" }] },
      { roomId: "elutuba", name: "Elutuba", englishName: "Living Room", datapoints: [{ dpId: 8, ga: "5/2/2", label: "Temperature Setpoint", dpt: "9.001" }] },
      { roomId: "magamistuba", name: "Magamistuba", englishName: "Bedroom", datapoints: [{ dpId: 11, ga: "5/3/2", label: "Temperature Setpoint", dpt: "9.001" }] },
      {
        roomId: "apartment", name: "Korter", englishName: "Apartment", datapoints: [
          { dpId: 1, ga: "5/0/2", label: "All Rooms (Away / Home)", dpt: "1.xxx", trueLabel: "Home", falseLabel: "Away" },
          { dpId: 19, ga: "5/0/3", label: "Ventilatsioon (Away / Home)", dpt: "1.xxx", trueLabel: "Home", falseLabel: "Away" }
        ]
      }
    ];
  }

  function openAddTimerModal(preferredRoomId) {
    const targets = getTimerTargets();
    editingTimerId = null;
    addTimerRoomId = targets.some((t) => t.roomId === preferredRoomId)
      ? preferredRoomId
      : targets[0].roomId;

    $("add-timer-title").textContent = "Add Weekly Timer";
    $("add-timer-subtitle").textContent = "Created active · Starts immediately";
    $("btn-submit-add-timer").textContent = "Create Timer";
    $("timer-name").value = "";
    $("timer-time").value = "07:00";
    setSelectedDays(ALL_DAYS);
    renderAddTimerRoomPills();
    updateAddTimerDatapointUI();
    $("modal-add-timer").classList.remove("hidden");
    setTimeout(() => $("timer-name").focus(), 20);
  }

  function openEditTimerModal(timer) {
    const targets = getTimerTargets();
    editingTimerId = timer.id;

    let matchedTarget = targets.find((t) => t.roomId === timer.roomId);
    if (!matchedTarget && timer.targetDpId != null) {
      matchedTarget = targets.find((t) => (t.datapoints || []).some((dp) => dp.dpId === timer.targetDpId));
    }
    addTimerRoomId = matchedTarget ? matchedTarget.roomId : targets[0].roomId;

    $("add-timer-title").textContent = "Edit Weekly Timer";
    $("add-timer-subtitle").textContent = "Weekly schedule";
    $("btn-submit-add-timer").textContent = "Save Changes";
    $("timer-name").value = timer.description || "";

    const hh = String(timer.hour != null ? timer.hour : 7).padStart(2, "0");
    const mm = String(timer.minute != null ? timer.minute : 0).padStart(2, "0");
    $("timer-time").value = `${hh}:${mm}`;

    const days = Array.isArray(timer.daysOfWeek) && timer.daysOfWeek.length ? timer.daysOfWeek : ALL_DAYS;
    setSelectedDays(days);
    renderAddTimerRoomPills();
    updateAddTimerDatapointUI(timer.targetDpId, timer.targetValue);
    $("modal-add-timer").classList.remove("hidden");
    setTimeout(() => $("timer-name").focus(), 20);
  }

  function closeAddTimerModal() {
    editingTimerId = null;
    $("modal-add-timer").classList.add("hidden");
  }

  function renderAddTimerRoomPills() {
    const targets = getTimerTargets();
    const wrap = $("timer-room-pills");
    wrap.innerHTML = "";
    for (const t of targets) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "room-pill" + (t.roomId === addTimerRoomId ? " active" : "");
      btn.textContent = t.name;
      btn.addEventListener("click", () => {
        addTimerRoomId = t.roomId;
        renderAddTimerRoomPills();
        updateAddTimerDatapointUI();
      });
      wrap.appendChild(btn);
    }
  }

  function getSelectedTimerTarget() {
    const targets = getTimerTargets();
    return targets.find((t) => t.roomId === addTimerRoomId) || targets[0];
  }

  function getSelectedTimerDatapoint() {
    const target = getSelectedTimerTarget();
    const dps = target.datapoints || [];
    if (dps.length <= 1) {
      return dps[0] || null;
    }
    const selVal = Number($("timer-dp-select").value);
    return dps.find((d) => d.dpId === selVal) || dps[0];
  }

  function updateAddTimerDatapointUI(presetDpId = null, presetValue = undefined) {
    const target = getSelectedTimerTarget();
    const dps = target.datapoints || [];
    const staticEl = $("timer-dp-static");
    const selectEl = $("timer-dp-select");

    if (dps.length === 1) {
      // Per-room Away/Home is bus-only (not a BAOS timer datapoint); only Korter exposes Away/Home DPs (5/0/2, 5/0/3).
      const dp = dps[0];
      staticEl.innerHTML = `<span>${escapeHtml(dp.label)}</span><span class="mono" style="color:var(--text-muted);font-size:0.78rem">DP ${dp.dpId} · ${escapeHtml(dp.ga)}</span>`;
      staticEl.classList.remove("hidden");
      selectEl.classList.add("hidden");
    } else {
      staticEl.classList.add("hidden");
      selectEl.classList.remove("hidden");
      selectEl.innerHTML = dps
        .map((dp) => `<option value="${dp.dpId}">${escapeHtml(dp.label)} (DP ${dp.dpId} · ${escapeHtml(dp.ga)})</option>`)
        .join("");
      if (presetDpId != null && dps.some((dp) => dp.dpId === presetDpId)) {
        selectEl.value = String(presetDpId);
      }
    }

    updateAddTimerValueUI(presetValue);
  }

  function updateAddTimerValueUI(presetValue = undefined) {
    const dp = getSelectedTimerDatapoint();
    if (!dp) return;
    const tempWrap = $("timer-val-temp-wrap");
    const boolWrap = $("timer-val-bool-wrap");

    if (dp.dpt === "9.001") {
      tempWrap.classList.remove("hidden");
      boolWrap.classList.add("hidden");
      let rawVal = typeof presetValue === "number" ? presetValue : Number(presetValue);
      if (presetValue === undefined || Number.isNaN(rawVal)) {
        const room = (state?.rooms || []).find((r) => r.id === addTimerRoomId);
        rawVal = typeof room?.setpoint === "number" ? room.setpoint : 21.5;
      }
      const clamped = Math.min(TEMP_MAX, Math.max(TEMP_MIN, rawVal));
      $("timer-temp-val").value = clamped.toFixed(1);
    } else {
      tempWrap.classList.add("hidden");
      boolWrap.classList.remove("hidden");
      $("btn-timer-bool-true").textContent = dp.trueLabel || "Home";
      $("btn-timer-bool-false").textContent = dp.falseLabel || "Away";
      const boolVal = presetValue === undefined ? true : Boolean(presetValue);
      setAddTimerBoolValue(boolVal);
    }
  }

  function setAddTimerBoolValue(val) {
    addTimerBoolValue = val;
    $("btn-timer-bool-true").className = "seg-btn" + (val ? " active-home" : "");
    $("btn-timer-bool-false").className = "seg-btn" + (!val ? " active-away" : "");
  }

  function setSelectedDays(days) {
    const set = new Set(days);
    $("timer-days-grid").querySelectorAll(".day-pill").forEach((btn) => {
      btn.classList.toggle("active", set.has(btn.dataset.day));
    });
  }

  function getSelectedDays() {
    const days = [];
    $("timer-days-grid").querySelectorAll(".day-pill.active").forEach((btn) => {
      days.push(btn.dataset.day);
    });
    return days;
  }

  function openDeleteTimerModal(timer) {
    pendingDeleteTimer = timer;
    const name = timer.description || ("Timer #" + timer.id);
    const detail = `${timer.timeFormatted || "—"} · ${timer.formattedValue || timer.targetValue}`;
    $("delete-timer-msg").innerHTML = `Delete timer <strong>${escapeHtml(name)}</strong> (${escapeHtml(detail)})? This will permanently remove it from KNX IP BAOS 777.`;
    $("modal-delete-timer").classList.remove("hidden");
  }

  function closeDeleteTimerModal() {
    pendingDeleteTimer = null;
    $("modal-delete-timer").classList.add("hidden");
  }

  // Timer modal event listeners
  $("btn-open-add-timer").addEventListener("click", () => openAddTimerModal("vannituba"));
  $("btn-close-add-timer").addEventListener("click", closeAddTimerModal);
  $("btn-cancel-add-timer").addEventListener("click", closeAddTimerModal);
  $("modal-add-timer").addEventListener("click", (e) => {
    if (e.target === $("modal-add-timer")) closeAddTimerModal();
  });

  $("timer-dp-select").addEventListener("change", () => updateAddTimerValueUI());
  $("btn-timer-bool-true").addEventListener("click", () => setAddTimerBoolValue(true));
  $("btn-timer-bool-false").addEventListener("click", () => setAddTimerBoolValue(false));

  $("btn-timer-temp-down").addEventListener("click", () => {
    const inp = $("timer-temp-val");
    const cur = Number(inp.value) || 21.0;
    inp.value = Math.max(TEMP_MIN, Math.round((cur - 0.5) * 2) / 2).toFixed(1);
  });
  $("btn-timer-temp-up").addEventListener("click", () => {
    const inp = $("timer-temp-val");
    const cur = Number(inp.value) || 21.0;
    inp.value = Math.min(TEMP_MAX, Math.round((cur + 0.5) * 2) / 2).toFixed(1);
  });

  $("timer-days-grid").querySelectorAll(".day-pill").forEach((btn) => {
    btn.addEventListener("click", () => btn.classList.toggle("active"));
  });

  document.querySelectorAll("[data-day-preset]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const p = btn.dataset.dayPreset;
      if (p === "all") setSelectedDays(ALL_DAYS);
      else if (p === "weekdays") setSelectedDays(["mon", "tue", "wed", "thu", "fri"]);
      else if (p === "weekends") setSelectedDays(["sat", "sun"]);
    });
  });

  $("form-add-timer").addEventListener("submit", async (e) => {
    e.preventDefault();
    const name = $("timer-name").value.trim();
    const days = getSelectedDays();
    const dp = getSelectedTimerDatapoint();
    const timeStr = $("timer-time").value || "";
    const parts = timeStr.split(":");
    const hour = Number(parts[0]);
    const minute = Number(parts[1]);

    if (!name) {
      toast("Please enter a timer name", "err");
      return;
    }
    if (!days.length) {
      toast("Select at least one day of the week", "err");
      return;
    }
    if (!dp || Number.isNaN(hour) || Number.isNaN(minute)) {
      toast("Please enter a valid time (HH:MM)", "err");
      return;
    }

    let value;
    if (dp.dpt === "9.001") {
      value = Number($("timer-temp-val").value);
      if (Number.isNaN(value) || value < TEMP_MIN || value > TEMP_MAX) {
        toast(`Temperature must be between ${TEMP_MIN.toFixed(1)} and ${TEMP_MAX.toFixed(1)} °C`, "err");
        return;
      }
      value = Math.round(value * 10) / 10;
    } else {
      value = addTimerBoolValue;
    }

    const submitBtn = $("btn-submit-add-timer");
    submitBtn.disabled = true;
    const payload = {
      name,
      dpId: dp.dpId,
      value,
      days,
      hour,
      minute
    };
    const isEdit = editingTimerId !== null;
    try {
      if (isEdit) {
        await apiPut(`/api/timers/${editingTimerId}`, payload);
      } else {
        await apiPost("/api/timers", payload);
      }
      closeAddTimerModal();
      toast(isEdit ? `Timer "${name}" updated` : `Timer "${name}" created`);
    } catch (err) {
      toast(err.message, "err");
    } finally {
      submitBtn.disabled = false;
    }
  });

  $("btn-close-delete-timer").addEventListener("click", closeDeleteTimerModal);
  $("btn-cancel-delete-timer").addEventListener("click", closeDeleteTimerModal);
  $("modal-delete-timer").addEventListener("click", (e) => {
    if (e.target === $("modal-delete-timer")) closeDeleteTimerModal();
  });
  $("btn-confirm-delete-timer").addEventListener("click", async () => {
    if (!pendingDeleteTimer) return;
    const t = pendingDeleteTimer;
    const btn = $("btn-confirm-delete-timer");
    btn.disabled = true;
    try {
      await apiDelete(`/api/timers/${t.id}`);
      closeDeleteTimerModal();
      toast(`Deleted timer "${t.description || t.id}"`);
    } catch (err) {
      toast(err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      closeAddTimerModal();
      closeDeleteTimerModal();
    }
  });

  function escapeHtml(str) {
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  // Initial fetch + SSE live stream
  async function loadInitial() {
    try {
      const resp = await fetch("/api/state");
      const data = await resp.json();
      telegrams = data.telegrams || [];
      renderState(data);
      renderTelegrams();
    } catch (e) {
      toast("Failed to load initial state: " + e.message, "err");
    }
  }

  function connectSse() {
    const es = new EventSource("/api/events");
    es.onopen = () => {
      sseLost = false;
      updateConnectionBadges();
    };
    es.onerror = () => {
      sseLost = true;
      updateConnectionBadges();
    };
    es.addEventListener("state", (ev) => {
      try {
        const data = JSON.parse(ev.data);
        sseLost = false;
        if (!telegrams.length && Array.isArray(data.telegrams)) {
          telegrams = data.telegrams;
          renderTelegrams();
        }
        renderState(data);
      } catch (err) {
        console.error("Bad state event", err);
      }
    });
    es.addEventListener("telegram", (ev) => {
      try {
        const rec = JSON.parse(ev.data);
        telegrams.unshift(rec);
        if (telegrams.length > 100) telegrams.pop();
        if (!logPaused) renderTelegrams();
      } catch (err) {
        console.error("Bad telegram event", err);
      }
    });
  }

  // --- Set Temperature vs Time Graph (Dashboard) ---
  const ROOM_COLORS = {
    vannituba: "#f59e0b",
    elutuba: "#38bdf8",
    magamistuba: "#10b981"
  };
  const FALLBACK_COLORS = ["#f59e0b", "#38bdf8", "#10b981", "#a78bfa"];
  const JS_DAY_TO_KEY = ["sun", "mon", "tue", "wed", "thu", "fri", "sat"];

  let selectedScheduleDay = JS_DAY_TO_KEY[new Date().getDay()];
  const hiddenScheduleRooms = new Set();
  let lastScheduleSig = null;
  let scheduleSeriesCache = [];
  let scheduleScaleCache = null;

  function todayDayKey() {
    return JS_DAY_TO_KEY[new Date().getDay()];
  }

  function nowMinutes() {
    const d = new Date();
    return d.getHours() * 60 + d.getMinutes();
  }

  function fmtMinutes(min) {
    const clamped = Math.max(0, Math.min(1440, Math.round(min)));
    if (clamped === 1440) return "24:00";
    const h = Math.floor(clamped / 60);
    const m = clamped % 60;
    return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}`;
  }

  function timerRunsOnDay(t, dayKey) {
    if (!Array.isArray(t.daysOfWeek) || t.daysOfWeek.length === 0) {
      return true;
    }
    return t.daysOfWeek.some((d) => String(d).toLowerCase() === dayKey);
  }

  function timerSortKey(t) {
    return (t.hour || 0) * 3600 + (t.minute || 0) * 60 + (typeof t.second === "number" ? t.second : 0);
  }

  function buildRoomSchedule(room, allTimers, dayKey, isToday, curMin) {
    const roomTimers = (allTimers || []).filter((t) =>
      t.enabled === true &&
      t.roomId === room.id &&
      t.dpt === "9.001" &&
      typeof t.targetValue === "number" &&
      typeof t.hour === "number" &&
      typeof t.minute === "number"
    );

    if (!roomTimers.length) {
      const sp = typeof room.setpoint === "number" ? room.setpoint : null;
      const segs = sp != null
        ? [{ start: 0, end: 1440, temp: sp, label: "No active timers (constant)", isManual: false }]
        : [];
      return {
        room,
        timerCount: 0,
        scheduledSegments: segs,
        effectiveSegments: segs,
        transitions: []
      };
    }

    // Carry-over value at 00:00 from the most recent timer firing before midnight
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

    // Today's scheduled transitions sorted chronologically (later second wins on same minute)
    const dayTimers = roomTimers
      .filter((t) => timerRunsOnDay(t, dayKey))
      .sort((a, b) => timerSortKey(a) - timerSortKey(b));

    const dedupEvents = [];
    for (const t of dayTimers) {
      const min = Math.max(0, Math.min(1439, t.hour * 60 + t.minute));
      const ev = {
        min,
        temp: t.targetValue,
        label: t.description || `Timer #${t.id}`
      };
      if (dedupEvents.length && dedupEvents[dedupEvents.length - 1].min === min) {
        dedupEvents[dedupEvents.length - 1] = ev;
      } else {
        dedupEvents.push(ev);
      }
    }

    const scheduled = [];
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

    // On today's view, reflect a manual setpoint override from now until the next scheduled timer
    let effective = scheduled;
    if (isToday && typeof room.setpoint === "number") {
      const activeIdx = scheduled.findIndex((seg) => curMin >= seg.start && curMin < seg.end);
      if (activeIdx >= 0 && Math.abs(room.setpoint - scheduled[activeIdx].temp) >= 0.05) {
        const seg = scheduled[activeIdx];
        const nextSegs = [];
        for (let i = 0; i < scheduled.length; i++) {
          if (i !== activeIdx) {
            nextSegs.push(scheduled[i]);
          } else {
            if (curMin > seg.start) {
              nextSegs.push({ ...seg, end: curMin });
            }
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

  function stepPathFromSegments(segments, xOf, yOf) {
    if (!segments.length) return "";
    let d = `M ${xOf(segments[0].start).toFixed(1)} ${yOf(segments[0].temp).toFixed(1)}`;
    for (let i = 0; i < segments.length; i++) {
      const seg = segments[i];
      if (i > 0) {
        d += ` L ${xOf(seg.start).toFixed(1)} ${yOf(seg.temp).toFixed(1)}`;
      }
      d += ` L ${xOf(seg.end).toFixed(1)} ${yOf(seg.temp).toFixed(1)}`;
    }
    return d;
  }

  function areaPathFromSegments(segments, xOf, yOf, baseY) {
    if (!segments.length) return "";
    const line = stepPathFromSegments(segments, xOf, yOf);
    const lastEnd = xOf(segments[segments.length - 1].end).toFixed(1);
    const firstStart = xOf(segments[0].start).toFixed(1);
    return `${line} L ${lastEnd} ${baseY.toFixed(1)} L ${firstStart} ${baseY.toFixed(1)} Z`;
  }

  function valueAtMinute(segments, min) {
    if (!segments.length) return null;
    for (const seg of segments) {
      if (min >= seg.start && min < seg.end) {
        return seg;
      }
    }
    return segments[segments.length - 1];
  }

  function renderScheduleDayPills() {
    const wrap = $("schedule-day-pills");
    if (!wrap) return;
    const today = todayDayKey();
    wrap.innerHTML = ALL_DAYS.map((d) => {
      const cls = [
        "schedule-day-btn",
        d === selectedScheduleDay ? "active" : "",
        d === today ? "is-today" : ""
      ].filter(Boolean).join(" ");
      return `<button type="button" class="${cls}" data-sched-day="${d}" title="${d === today ? DAY_LABELS[d] + " (Today)" : DAY_LABELS[d]}">${DAY_LABELS[d]}</button>`;
    }).join("");
    wrap.querySelectorAll("[data-sched-day]").forEach((btn) => {
      btn.addEventListener("click", () => {
        selectedScheduleDay = btn.dataset.schedDay;
        lastScheduleSig = null;
        if (state) renderScheduleChart(state.rooms || [], state.timers || []);
      });
    });
  }

  function renderScheduleChart(rooms, timers) {
    const svg = $("schedule-chart");
    const wrap = $("schedule-chart-wrap");
    const legendEl = $("schedule-legend");
    if (!svg || !wrap || !legendEl) return;

    const W = Math.max(320, Math.round(wrap.clientWidth || 820));
    const H = Math.max(200, Math.round(wrap.clientHeight || 260));

    const today = todayDayKey();
    const isToday = selectedScheduleDay === today;
    const curMin = nowMinutes();

    const sig = JSON.stringify({
      W,
      H,
      day: selectedScheduleDay,
      today,
      nowBucket: isToday ? curMin : -1,
      hidden: [...hiddenScheduleRooms].sort(),
      rooms: (rooms || []).map((r) => [r.id, r.name, r.setpoint]),
      timers: (timers || [])
        .filter((t) => t.dpt === "9.001")
        .map((t) => [t.id, t.enabled, t.roomId, t.targetValue, t.hour, t.minute, t.second, t.daysOfWeek, t.description])
    });
    if (sig === lastScheduleSig) {
      return;
    }
    lastScheduleSig = sig;
    svg.setAttribute("viewBox", `0 0 ${W} ${H}`);

    renderScheduleDayPills();

    const series = (rooms || []).map((room, idx) => {
      const color = ROOM_COLORS[room.id] || FALLBACK_COLORS[idx % FALLBACK_COLORS.length];
      const built = buildRoomSchedule(room, timers, selectedScheduleDay, isToday, curMin);
      return { ...built, color, hidden: hiddenScheduleRooms.has(room.id) };
    });
    scheduleSeriesCache = series;

    // Legend with toggle per room
    legendEl.innerHTML = "";
    for (const s of series) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "legend-chip" + (s.hidden ? " off" : "");
      const spText = typeof s.room.setpoint === "number" ? `${s.room.setpoint.toFixed(1)}°` : "—";
      const metaText = s.timerCount > 0 ? `${spText} · ${s.timerCount} timer${s.timerCount === 1 ? "" : "s"}` : `${spText} · constant`;
      btn.innerHTML = `
        <span class="legend-swatch" style="background:${s.color}"></span>
        <span>${escapeHtml(s.room.name)}</span>
        <span class="legend-meta mono">${escapeHtml(metaText)}</span>
      `;
      btn.addEventListener("click", () => {
        if (hiddenScheduleRooms.has(s.room.id)) hiddenScheduleRooms.delete(s.room.id);
        else hiddenScheduleRooms.add(s.room.id);
        lastScheduleSig = null;
        renderScheduleChart(state?.rooms || [], state?.timers || []);
      });
      legendEl.appendChild(btn);
    }

    const visibleSeries = series.filter((s) => !s.hidden && s.effectiveSegments.length > 0);

    // Chart geometry (1 SVG unit == 1 CSS pixel for razor-sharp text & circles)
    const padL = 40;
    const padR = 14;
    const padT = 20;
    const padB = 26;
    const plotW = W - padL - padR;
    const plotH = H - padT - padB;

    // Determine nice Y range
    let minT = Infinity;
    let maxT = -Infinity;
    for (const s of visibleSeries) {
      for (const seg of [...s.scheduledSegments, ...s.effectiveSegments]) {
        if (seg.temp < minT) minT = seg.temp;
        if (seg.temp > maxT) maxT = seg.temp;
      }
    }
    if (!Number.isFinite(minT) || !Number.isFinite(maxT)) {
      minT = 18;
      maxT = 25;
    }
    const yMin = Math.max(10, Math.floor(minT - 1));
    const yMax = Math.min(35, Math.max(yMin + 2, Math.ceil(maxT + 1)));

    const xOf = (min) => padL + (min / 1440) * plotW;
    const yOf = (temp) => padT + ((yMax - temp) / (yMax - yMin)) * plotH;
    scheduleScaleCache = { W, H, padL, padR, padT, padB, plotW, plotH, yMin, yMax, xOf, yOf };

    const parts = [];
    parts.push(`<defs>`);
    for (const s of series) {
      parts.push(`
        <linearGradient id="grad-${escapeHtml(s.room.id)}" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="${s.color}" stop-opacity="0.16"/>
          <stop offset="100%" stop-color="${s.color}" stop-opacity="0.01"/>
        </linearGradient>
      `);
    }
    parts.push(`</defs>`);

    // Horizontal Y grid & labels
    const yRange = yMax - yMin;
    const yStep = yRange > 8 ? 2 : 1;
    for (let t = yMin; t <= yMax; t += yStep) {
      const y = yOf(t).toFixed(1);
      parts.push(`<line class="chart-grid" x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}"/>`);
      parts.push(`<text class="chart-axis-text" x="${padL - 8}" y="${(Number(y) + 4).toFixed(1)}" text-anchor="end">${t}°</text>`);
    }

    // Vertical X grid & labels (every 3h on desktop, every 6h on narrow mobile)
    const hourStep = W < 460 ? 6 : 3;
    for (let h = 0; h <= 24; h += hourStep) {
      const x = xOf(h * 60).toFixed(1);
      parts.push(`<line class="chart-grid" x1="${x}" y1="${padT}" x2="${x}" y2="${padT + plotH}"/>`);
      const anchor = h === 0 ? "start" : (h === 24 ? "end" : "middle");
      parts.push(`<text class="chart-axis-text" x="${x}" y="${H - 7}" text-anchor="${anchor}">${String(h).padStart(2, "0")}:00</text>`);
    }

    // Render room curves
    if (!visibleSeries.length) {
      parts.push(`<text class="chart-axis-text" x="${W / 2}" y="${H / 2}" text-anchor="middle">No room setpoint data visible</text>`);
    } else {
      for (const s of visibleSeries) {
        const areaD = areaPathFromSegments(s.effectiveSegments, xOf, yOf, padT + plotH);
        parts.push(`<path d="${areaD}" fill="url(#grad-${escapeHtml(s.room.id)})"/>`);

        // If today has a manual override, show underlying timer schedule faintly dotted
        if (s.effectiveSegments !== s.scheduledSegments) {
          const schedD = stepPathFromSegments(s.scheduledSegments, xOf, yOf);
          parts.push(`<path d="${schedD}" fill="none" stroke="${s.color}" stroke-width="1.5" stroke-dasharray="4 4" opacity="0.45"/>`);
        }

        const lineD = stepPathFromSegments(s.effectiveSegments, xOf, yOf);
        const dashAttr = s.timerCount === 0 ? ` stroke-dasharray="6 4"` : "";
        parts.push(`<path d="${lineD}" fill="none" stroke="${s.color}" stroke-width="2.6" stroke-linejoin="round" stroke-linecap="round"${dashAttr}/>`);

        // Transition point dots
        for (const ev of s.transitions) {
          const cx = xOf(ev.min).toFixed(1);
          const cy = yOf(ev.temp).toFixed(1);
          parts.push(`<circle cx="${cx}" cy="${cy}" r="3.6" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.5"/>`);
        }
      }
    }

    // Current time ("Now") marker on today's schedule
    if (isToday) {
      const nowX = xOf(curMin).toFixed(1);
      parts.push(`<line class="chart-now-line" x1="${nowX}" y1="${padT}" x2="${nowX}" y2="${padT + plotH}"/>`);
      parts.push(`<text class="chart-now-tag" x="${nowX}" y="${padT - 5}" text-anchor="middle">NOW ${fmtMinutes(curMin)}</text>`);
      for (const s of visibleSeries) {
        const seg = valueAtMinute(s.effectiveSegments, curMin);
        if (seg) {
          parts.push(`<circle cx="${nowX}" cy="${yOf(seg.temp).toFixed(1)}" r="4.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="2"/>`);
        }
      }
    }

    // Hover crosshair group (updated dynamically on pointermove)
    parts.push(`<g id="chart-hover-layer" style="display:none"></g>`);

    svg.innerHTML = parts.join("");
  }

  function initScheduleChartHover() {
    const wrap = $("schedule-chart-wrap");
    const svg = $("schedule-chart");
    const tt = $("schedule-tooltip");
    if (!wrap || !svg || !tt) return;

    function updateHover(clientX) {
      if (!scheduleScaleCache || !scheduleSeriesCache.length) return;
      const rect = svg.getBoundingClientRect();
      if (rect.width <= 0) return;
      const { W, padL, padT, plotW, plotH, xOf, yOf } = scheduleScaleCache;
      const svgX = ((clientX - rect.left) / rect.width) * W;
      const clampedX = Math.max(padL, Math.min(padL + plotW, svgX));
      let min = ((clampedX - padL) / plotW) * 1440;

      // Snap to nearby timer transition within 10 minutes, otherwise nearest 5 minutes
      const visible = scheduleSeriesCache.filter((s) => !s.hidden && s.effectiveSegments.length > 0);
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
        }
        hoverLayer.innerHTML = items.join("");
        hoverLayer.style.display = "";
      }

      const rowsHtml = visible.map((s) => {
        const seg = valueAtMinute(s.effectiveSegments, min);
        if (!seg) return "";
        return `
          <div class="st-row">
            <span class="st-room"><span class="legend-swatch" style="background:${s.color}"></span>${escapeHtml(s.room.name)}</span>
            <span class="st-val">${seg.temp.toFixed(1)} °C</span>
          </div>
          <div class="st-src">${escapeHtml(seg.label)}</div>
        `;
      }).join("");

      tt.innerHTML = `<div class="st-time">${DAY_LABELS[selectedScheduleDay]} · ${fmtMinutes(min)}</div>${rowsHtml}`;
      tt.classList.remove("hidden");

      const relX = clientX - rect.left;
      const ttW = tt.offsetWidth || 200;
      const placeLeft = relX > rect.width * 0.58;
      const leftPx = placeLeft ? Math.max(8, relX - ttW - 14) : Math.min(rect.width - ttW - 8, relX + 14);
      tt.style.left = `${Math.round(leftPx)}px`;
    }

    function clearHover() {
      const hoverLayer = svg.querySelector("#chart-hover-layer");
      if (hoverLayer) hoverLayer.style.display = "none";
      tt.classList.add("hidden");
    }

    wrap.addEventListener("pointermove", (e) => updateHover(e.clientX));
    wrap.addEventListener("pointerdown", (e) => updateHover(e.clientX));
    wrap.addEventListener("pointerleave", clearHover);

    if (typeof ResizeObserver !== "undefined") {
      new ResizeObserver(() => {
        if (state) renderScheduleChart(state.rooms || [], state.timers || []);
      }).observe(wrap);
    }
  }

  initScheduleChartHover();

  setInterval(() => {
    refreshRelativeTimes();
    if (state) renderScheduleChart(state.rooms || [], state.timers || []);
  }, 60000);
  // Floating instant tooltip for [data-tooltip] elements (never clipped by table scroll containers)
  const tooltipEl = document.createElement("div");
  tooltipEl.className = "floating-tooltip hidden";
  tooltipEl.setAttribute("role", "tooltip");
  document.body.appendChild(tooltipEl);

  let tooltipTarget = null;
  function showTooltip(target) {
    const text = target.getAttribute("data-tooltip");
    if (!text) return;
    tooltipTarget = target;
    tooltipEl.textContent = text;
    tooltipEl.classList.remove("hidden");
    const rect = target.getBoundingClientRect();
    const ttRect = tooltipEl.getBoundingClientRect();
    const left = Math.max(8, Math.min(window.innerWidth - ttRect.width - 8, rect.left + rect.width / 2 - ttRect.width / 2));
    const top = rect.top > ttRect.height + 12 ? rect.top - ttRect.height - 8 : rect.bottom + 8;
    tooltipEl.style.left = `${Math.round(left)}px`;
    tooltipEl.style.top = `${Math.round(top)}px`;
  }

  function hideTooltip(target) {
    if (!target || target === tooltipTarget) {
      tooltipTarget = null;
      tooltipEl.classList.add("hidden");
    }
  }

  document.addEventListener("pointerover", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el) showTooltip(el);
  });
  document.addEventListener("pointerout", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el && !el.contains(e.relatedTarget)) hideTooltip(el);
  });
  document.addEventListener("focusin", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el) showTooltip(el);
  });
  document.addEventListener("focusout", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el) hideTooltip(el);
  });

  loadInitial();
  connectSse();
})();
