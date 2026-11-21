(() => {
  "use strict";

  let state = null;
  let telegrams = [];
  let logPaused = false;
  const activeSliders = new Set();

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

  // Top-level controls
  $("btn-refresh").addEventListener("click", async () => {
    try {
      await apiPost("/api/ga/read", {});
      toast("Requested bus & BAOS refresh");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-read-all-ga").addEventListener("click", async () => {
    try {
      await apiPost("/api/ga/read", {});
      toast("Reading all group addresses from KNX bus…");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  async function setAllMode(home) {
    const includeVentilation = $("chk-include-vent").checked;
    const includeComfort = $("chk-include-comfort").checked;
    try {
      const res = await apiPost("/api/apartment/all-mode", {
        home,
        includeVentilation,
        includeComfort
      });
      const label = home ? "Home" : "Away";
      toast(`Set ${res.written ? res.written.length : "all"} targets to ${label}`);
    } catch (e) {
      toast(e.message, "err");
    }
  }

  $("btn-all-home").addEventListener("click", () => setAllMode(true));
  $("btn-all-away").addEventListener("click", () => setAllMode(false));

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
      toast("Comfort mode ON (5/0/2)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-comfort-off").addEventListener("click", async () => {
    try {
      await apiPost("/api/apartment/comfort", { on: false });
      toast("Comfort mode OFF (5/0/2)");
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
    setPill($("badge-baos"), baos.connected ? "pill-ok" : "pill-err", `<span class="dot"></span>BAOS REST`);
    setPill($("badge-knx"), tunnel.connected ? "pill-ok" : "pill-err", `<span class="dot"></span>KNX Bus`);

    renderApartment(s.apartment || {});
    renderRooms(s.rooms || []);
    renderGaTable(s.groupAddresses || []);
    renderBaosInfo(baos, tunnel, s.timers || []);
  }

  function renderApartment(apt) {
    const summaryEl = $("all-rooms-summary");
    if (apt.roomsKnownCount === 0) {
      summaryEl.textContent = "Waiting for room bus status…";
    } else if (apt.allRoomsHome) {
      summaryEl.textContent = "All 3 rooms are Home";
    } else if (apt.allRoomsAway) {
      summaryEl.textContent = "All 3 rooms are Away";
    } else {
      summaryEl.textContent = `${apt.roomsHomeCount}/${apt.roomsKnownCount} rooms Home`;
    }

    const heatPill = $("any-heating-pill");
    if (apt.anyHeating) {
      setPill(heatPill, "pill-heat", "🔥 Heating Active");
    } else {
      setPill(heatPill, "pill-idle", "Heating Idle");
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

    // Comfort
    const comfortPill = $("comfort-status-pill");
    if (apt.comfortMode === true) {
      setPill(comfortPill, "pill-ok", "ON");
    } else if (apt.comfortMode === false) {
      setPill(comfortPill, "pill-away", "OFF");
    } else {
      setPill(comfortPill, "pill-muted", "Unknown");
    }
    $("btn-comfort-on").className = "seg-btn" + (apt.comfortMode === true ? " active-on" : "");
    $("btn-comfort-off").className = "seg-btn" + (apt.comfortMode === false ? " active-away" : "");

    $("apt-flag-val").textContent = apt.statusFlag === null || apt.statusFlag === undefined
      ? "—"
      : (apt.statusFlag ? "1 (Active)" : "0");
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
          <span>Floor Sensor</span>
          <span class="mono">${room.gas.floorTemp}</span>
        </div>
        <div class="temp-val"><span data-field="floorTemp">—</span><span class="unit">°C</span></div>
      </div>
    ` : "";

    card.innerHTML = `
      <div class="card-head" style="margin-bottom:0">
        <div>
          <div class="room-title">
            <h3>${room.name}</h3>
            <span class="room-en">${room.englishName}</span>
          </div>
          <div class="card-sub">Controller <span class="mono">${room.controllerPa}</span></div>
        </div>
        <span data-field="heatingPill" class="pill pill-idle">—</span>
      </div>

      <div class="segmented" role="group" aria-label="${room.name} Away or Home">
        <button class="seg-btn" data-action="home">Home</button>
        <button class="seg-btn" data-action="away">Away</button>
      </div>

      <div class="temps-row ${room.hasFloorSensor ? "dual" : ""}">
        <div class="temp-box">
          <div class="temp-label">
            <span>Air Sensor</span>
            <span class="mono">${room.gas.airTemp}</span>
          </div>
          <div class="temp-val"><span data-field="airTemp">—</span><span class="unit">°C</span></div>
        </div>
        ${floorHtml}
      </div>

      <div class="setpoint-box">
        <div class="setpoint-head">
          <span class="temp-label">Target Setpoint</span>
          <span class="mono" style="font-size:0.74rem;color:var(--text-muted)">${room.gas.setpoint}</span>
        </div>
        <div class="setpoint-controls">
          <button class="step-btn" data-action="step-down" aria-label="Decrease setpoint">−</button>
          <div class="setpoint-display">
            <div class="setpoint-num"><span data-field="setpoint">—</span> °C</div>
            <div class="setpoint-delta" data-field="delta"></div>
          </div>
          <button class="step-btn" data-action="step-up" aria-label="Increase setpoint">+</button>
        </div>
        <input class="sp-slider" type="range" min="15" max="28" step="0.5" value="21" data-field="slider" aria-label="${room.name} temperature setpoint">
        <div class="slider-ticks"><span>15°</span><span>21.5°</span><span>28°</span></div>
      </div>

      <div class="room-meta">
        <span>Mode GA <span class="mono">${room.gas.home}</span> · Valve <span class="mono">${room.gas.heating}</span></span>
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
        slider.value = Math.min(28, Math.max(15, room.setpoint));
      }
    }

    const deltaEl = card.querySelector('[data-field="delta"]');
    if (typeof room.setpoint === "number" && typeof room.airTemp === "number") {
      const diff = room.setpoint - room.airTemp;
      const sign = diff > 0 ? "+" : "";
      let extra = "";
      if (room.hasFloorSensor && typeof room.setpointMirror === "number" && Math.abs(room.setpointMirror - room.setpoint) > 0.05) {
        extra = ` · mirror ${room.setpointMirror.toFixed(1)}°`;
      }
      deltaEl.textContent = `${sign}${diff.toFixed(1)} °C vs air${extra}`;
    } else {
      deltaEl.textContent = "";
    }

    card.querySelector('[data-field="updated"]').textContent = "Updated " + fmtTime(room.updatedAt);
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
    const next = Math.min(30, Math.max(10, Math.round((current + delta) * 2) / 2));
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
      const readBtn = document.createElement("button");
      readBtn.className = "small-btn";
      readBtn.textContent = "Read";
      readBtn.addEventListener("click", async () => {
        try {
          await apiPost("/api/ga/read", { ga: g.ga });
          toast(`Read requested for ${g.ga}`);
        } catch (e) {
          toast(e.message, "err");
        }
      });
      actions.appendChild(readBtn);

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
          input.min = "5";
          input.max = "35";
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

  // BAOS info & timers
  function renderBaosInfo(baos, tunnel, timers) {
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

    const tbody = $("timers-table-body");
    if (!timers.length) {
      tbody.innerHTML = `<tr><td colspan="7" style="color:var(--text-muted)">No timers loaded from BAOS.</td></tr>`;
      return;
    }
    tbody.innerHTML = timers.map((t) => `
      <tr>
        <td class="mono">${t.id}</td>
        <td><strong>${escapeHtml(t.description || "—")}</strong></td>
        <td><span class="pill ${t.enabled ? "pill-ok" : "pill-muted"}">${t.enabled ? "Enabled" : "Disabled"}</span></td>
        <td>${escapeHtml(t.triggerType || "—")}</td>
        <td class="mono">${escapeHtml(t.schedule || "—")}</td>
        <td>${escapeHtml(t.targetLabel || "—")} ${t.targetGa ? `<span class="mono">(${escapeHtml(t.targetGa)})</span>` : ""}</td>
        <td class="mono">${escapeHtml(t.targetValue != null ? String(t.targetValue) : "—")}</td>
      </tr>
    `).join("");
  }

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
      setPill($("badge-sse"), "pill-ok", `<span class="dot"></span>Live`);
    };
    es.onerror = () => {
      setPill($("badge-sse"), "pill-err", `<span class="dot"></span>Reconnecting`);
    };
    es.addEventListener("state", (ev) => {
      try {
        const data = JSON.parse(ev.data);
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

  loadInitial();
  connectSse();
})();
