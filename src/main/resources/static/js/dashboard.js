import { apiPost } from "./api.js";
import { $, escapeHtml, fmtRelativeTime, fmtTemp, refreshActiveTooltip, setPill, TEMP_MAX, TEMP_MIN, toast } from "./ui.js";

const STEPPER_DEBOUNCE_MS = 700;
const activeSliders = new Set();
const pendingSetpoints = new Map(); // roomId -> { value: number, timerId: number }
let getStateRef = () => null;

export function initDashboard(getState) {
  getStateRef = getState;

  $("btn-vent-home").addEventListener("click", async () => {
    const wasCooling = getStateRef()?.apartment?.cooling?.state === "RUNNING";
    const wasFireplace = getStateRef()?.apartment?.fireplace?.state === "RUNNING";
    try {
      await apiPost("/api/apartment/ventilation", { home: true });
      if (wasCooling) toast("Stopped Cooling & set Ventilation to Home");
      else if (wasFireplace) toast("Stopped Fireplace & set Ventilation to Home");
      else toast("Ventilation set to Home (5/0/3)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-vent-away").addEventListener("click", async () => {
    const wasCooling = getStateRef()?.apartment?.cooling?.state === "RUNNING";
    const wasFireplace = getStateRef()?.apartment?.fireplace?.state === "RUNNING";
    try {
      await apiPost("/api/apartment/ventilation", { home: false });
      if (wasCooling) toast("Stopped Cooling & set Ventilation to Away");
      else if (wasFireplace) toast("Stopped Fireplace & set Ventilation to Away");
      else toast("Ventilation set to Away (5/0/3)");
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-vent-cooling").addEventListener("click", async () => {
    const cooling = getStateRef()?.apartment?.cooling;
    const cState = cooling?.state || "DISABLED";
    if (cState === "RUNNING") {
      // Clicking while Running does nothing
      return;
    }
    if (cState !== "ENABLED") {
      const reasons = cooling?.disabledReasons?.length
        ? cooling.disabledReasons.join(" · ")
        : "Cooling conditions are not met";
      toast(`Cooling disabled: ${reasons}`, "err");
      return;
    }
    try {
      const res = await apiPost("/api/apartment/cooling", {});
      toast(`Started ${res.buttonLabel || "Cooling 25min"} on Vallox`);
    } catch (e) {
      toast(e.message, "err");
    }
  });

  $("btn-vent-fireplace")?.addEventListener("click", async () => {
    const fp = getStateRef()?.apartment?.fireplace;
    const fpState = fp?.state || "DISABLED";
    if (fpState === "RUNNING") {
      return;
    }
    if (fpState !== "ENABLED") {
      toast(`Fireplace disabled: ${fp?.disabledReason || "Vallox ventilation data is missing"}`, "err");
      return;
    }
    try {
      const res = await apiPost("/api/apartment/fireplace", {});
      toast(`Started ${res.buttonLabel || "Fireplace"} on Vallox`);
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
}

export function renderApartment(apt) {
  if (apt.title) {
    $("app-title").textContent = apt.title;
    document.title = apt.title;
  }

  const cooling = apt.cooling || {
    state: "DISABLED",
    remainingMinutes: 0,
    buttonLabel: "Cooling 25min",
    disabledReasons: []
  };
  const fireplace = apt.fireplace || {
    state: "DISABLED",
    remainingMinutes: 0,
    indefinite: false,
    buttonLabel: "Fireplace",
    disabledReason: "Vallox ventilation data is missing"
  };
  const isCoolingRunning = cooling.state === "RUNNING";
  const isFireplaceRunning = !isCoolingRunning && fireplace.state === "RUNNING";

  const ventCard = $("vent-card");
  if (ventCard) {
    ventCard.classList.toggle("heating-on", apt.ventilationHeating === true);
  }
  const ventHeatPill = $("vent-heating-pill");
  if (ventHeatPill) {
    if (apt.ventilationHeating === true) {
      setPill(ventHeatPill, "pill-heat", "🔥 Heating ON");
    } else if (apt.ventilationHeating === false) {
      setPill(ventHeatPill, "pill-idle", "Idle");
    } else {
      setPill(ventHeatPill, "pill-muted", "Heater —");
    }
  }

  const ventPill = $("vent-status-pill");
  if (isCoolingRunning) {
    setPill(ventPill, "pill-cool", `❄️ Cooling · ${cooling.remainingMinutes}m`);
  } else if (isFireplaceRunning) {
    const fpLabel = fireplace.indefinite ? "🔥 Fireplace" : `🔥 Fireplace · ${fireplace.remainingMinutes}m`;
    setPill(ventPill, "pill-fireplace", fpLabel);
  } else if (apt.ventilationHome === true) {
    setPill(ventPill, "pill-ok", "Home");
  } else if (apt.ventilationHome === false) {
    setPill(ventPill, "pill-away", "Away");
  } else {
    setPill(ventPill, "pill-muted", "Unknown");
  }
  $("btn-vent-home").className = "seg-btn" + (!isCoolingRunning && !isFireplaceRunning && apt.ventilationHome === true ? " active-home" : "");
  $("btn-vent-away").className = "seg-btn" + (!isCoolingRunning && !isFireplaceRunning && apt.ventilationHome === false ? " active-away" : "");

  const coolBtn = $("btn-vent-cooling");
  coolBtn.textContent = cooling.buttonLabel || "Cooling 25min";
  if (isCoolingRunning) {
    coolBtn.className = "seg-btn active-cooling";
    coolBtn.setAttribute("aria-disabled", "false");
    coolBtn.setAttribute("aria-pressed", "true");
    coolBtn.removeAttribute("data-tooltip");
  } else if (cooling.state === "ENABLED") {
    coolBtn.className = "seg-btn";
    coolBtn.setAttribute("aria-disabled", "false");
    coolBtn.setAttribute("aria-pressed", "false");
    coolBtn.removeAttribute("data-tooltip");
  } else {
    coolBtn.className = "seg-btn seg-btn-disabled";
    coolBtn.setAttribute("aria-disabled", "true");
    coolBtn.setAttribute("aria-pressed", "false");
    const reasons = cooling.disabledReasons?.length
      ? cooling.disabledReasons.map((r) => `• ${r}`).join("\n")
      : "• Cooling conditions not met";
    coolBtn.setAttribute("data-tooltip", `Cooling disabled:\n${reasons}`);
  }

  const fpBtn = $("btn-vent-fireplace");
  if (fpBtn) {
    fpBtn.textContent = fireplace.buttonLabel || "Fireplace";
    if (isFireplaceRunning) {
      fpBtn.className = "seg-btn active-fireplace";
      fpBtn.setAttribute("aria-disabled", "false");
      fpBtn.setAttribute("aria-pressed", "true");
      fpBtn.removeAttribute("data-tooltip");
    } else if (fireplace.state === "ENABLED") {
      fpBtn.className = "seg-btn";
      fpBtn.setAttribute("aria-disabled", "false");
      fpBtn.setAttribute("aria-pressed", "false");
      fpBtn.removeAttribute("data-tooltip");
    } else {
      fpBtn.className = "seg-btn seg-btn-disabled";
      fpBtn.setAttribute("aria-disabled", "true");
      fpBtn.setAttribute("aria-pressed", "false");
      fpBtn.setAttribute("data-tooltip", `Fireplace disabled:\n• ${fireplace.disabledReason || "Vallox ventilation data is missing"}`);
    }
  }
  refreshActiveTooltip();

  const comfortPill = $("comfort-status-pill");
  const roomsKnown = apt.roomsKnownCount || 0;
  const roomsMixed = roomsKnown > 0 && !apt.allRoomsHome && !apt.allRoomsAway;
  let allRoomsState = null;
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

export function renderRooms(rooms) {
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

export function refreshRelativeTimes() {
  document.querySelectorAll(".room-card").forEach((card) => {
    const el = card.querySelector('[data-field="updated"]');
    if (el) {
      el.textContent = "Updated " + fmtRelativeTime(card.dataset.updatedAt);
    }
  });
}

function createRoomCard(room) {
  const card = document.createElement("article");
  card.className = "card room-card";
  card.dataset.room = room.id;

  const floorHtml = room.hasFloorSensor ? `
    <div class="temp-box floor-box">
      <div class="temp-label"><span>Floor</span></div>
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
        <div class="temp-label"><span>Air</span></div>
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
      <input class="sp-slider" type="range" min="${TEMP_MIN}" max="${TEMP_MAX}" step="0.5" value="21" data-field="slider" aria-label="${escapeHtml(room.name)} temperature setpoint">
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
  slider.addEventListener("pointerdown", () => {
    cancelPendingSetpoint(room.id);
    activeSliders.add(room.id);
  });
  slider.addEventListener("touchstart", () => {
    cancelPendingSetpoint(room.id);
    activeSliders.add(room.id);
  }, { passive: true });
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

  if (!activeSliders.has(room.id) && !pendingSetpoints.has(room.id)) {
    card.querySelector('[data-field="setpoint"]').textContent = fmtTemp(room.setpoint);
    card.querySelector(".setpoint-num")?.classList.remove("is-pending");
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

function cancelPendingSetpoint(roomId) {
  const entry = pendingSetpoints.get(roomId);
  if (entry) {
    clearTimeout(entry.timerId);
    pendingSetpoints.delete(roomId);
  }
  const card = document.querySelector(`.room-card[data-room="${roomId}"]`);
  card?.querySelector(".setpoint-num")?.classList.remove("is-pending");
}

async function sendRoomSetpoint(roomId, value) {
  const rounded = Math.round(value * 10) / 10;
  try {
    await apiPost(`/api/rooms/${roomId}/setpoint`, { value: rounded });
    toast(`${roomId} setpoint -> ${rounded.toFixed(1)} °C`);
  } catch (e) {
    toast(e.message, "err");
    // Re-sync displayed setpoint from latest known state on failure
    const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
    const card = document.querySelector(`.room-card[data-room="${roomId}"]`);
    if (card && room && !pendingSetpoints.has(roomId)) {
      card.querySelector('[data-field="setpoint"]').textContent = fmtTemp(room.setpoint);
      if (typeof room.setpoint === "number") {
        card.querySelector('[data-field="slider"]').value = Math.min(TEMP_MAX, Math.max(TEMP_MIN, room.setpoint));
      }
    }
  } finally {
    const entry = pendingSetpoints.get(roomId);
    if (entry && entry.value === rounded) {
      pendingSetpoints.delete(roomId);
      const card = document.querySelector(`.room-card[data-room="${roomId}"]`);
      card?.querySelector(".setpoint-num")?.classList.remove("is-pending");
    }
  }
}

function stepSetpoint(roomId, delta) {
  const state = getStateRef();
  if (!state) return;
  const room = (state.rooms || []).find((r) => r.id === roomId);
  const existing = pendingSetpoints.get(roomId);
  const current = existing
    ? existing.value
    : (typeof room?.setpoint === "number" ? room.setpoint : 21.0);
  const next = Math.min(TEMP_MAX, Math.max(TEMP_MIN, Math.round((current + delta) * 2) / 2));

  if (existing) {
    clearTimeout(existing.timerId);
  }

  const card = document.querySelector(`.room-card[data-room="${roomId}"]`);
  if (card) {
    card.querySelector('[data-field="setpoint"]').textContent = next.toFixed(1);
    card.querySelector(".setpoint-num")?.classList.add("is-pending");
    const slider = card.querySelector('[data-field="slider"]');
    if (slider) slider.value = String(next);
  }

  const timerId = setTimeout(() => {
    const cur = pendingSetpoints.get(roomId);
    if (!cur || cur.timerId !== timerId) return;
    sendRoomSetpoint(roomId, cur.value);
  }, STEPPER_DEBOUNCE_MS);
  pendingSetpoints.set(roomId, { value: next, timerId });
}
