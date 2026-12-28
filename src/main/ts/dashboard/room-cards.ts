import { apiPost } from "../core/api.ts";
import { $, errorMessage, escapeHtml, fmtTemp, TEMP_MAX, TEMP_MIN, toast } from "../core/dom.ts";
import { renderMechTitleHtml, updateMechTitle } from "../core/mech-font.ts";
import {
  renderJogTriangleSvg,
  renderLcdHeatingHtml,
  renderLcdPresenceHtml,
  renderLcdTempHtml,
  renderRoundModeSvg,
  renderSegMeterCells,
  renderSetpointIconSvg,
  SEG_METER_COUNT,
  updateLcdHeating,
  updateLcdPresence,
  updateLcdTemp,
  updateSegMeter
} from "./room-svg.ts";

const STEPPER_DEBOUNCE_MS = 700;
const COMMIT_GRACE_MS = 1200;

interface PendingSetpoint {
  value: number;
  timerId: ReturnType<typeof setTimeout> | null;
  reqId: number;
  committed?: boolean;
}

const activeSliders = new Set<string>();
const pendingSetpoints = new Map<string, PendingSetpoint>();
const roomModeInFlight = new Set<string>();
let nextSetpointReqId = 0;
let nextJogGradId = 0;
let getStateRef: () => AppState | null = () => null;

function escapeSelectorVal(val: unknown): string {
  if (typeof CSS !== "undefined" && typeof CSS.escape === "function") {
    return CSS.escape(String(val));
  }
  return String(val).replace(/["\\]/g, "\\$&");
}

function findRoomCard(roomId: string): Element | null {
  return document.querySelector(`.room-card[data-room="${escapeSelectorVal(roomId)}"]`);
}

function renderRoomModeButton(btn: Element | null, homeState: boolean | null | undefined): void {
  if (!btn) return;
  if (homeState === true) {
    btn.setAttribute("aria-checked", "true");
    btn.setAttribute("data-state", "home");
  } else if (homeState === false) {
    btn.setAttribute("aria-checked", "false");
    btn.setAttribute("data-state", "away");
  } else {
    btn.setAttribute("aria-checked", "false");
    btn.setAttribute("data-state", "unknown");
  }
}

function resolvePrimaryRoomTemp(room: RoomState): { value: number | null; label: string } {
  const hasAir = typeof room.airTemp === "number" && Number.isFinite(room.airTemp);
  if (!room.hasFloorSensor) {
    return { value: hasAir ? room.airTemp! : null, label: "Air temperature" };
  }
  const hasFloor = typeof room.floorTemp === "number" && Number.isFinite(room.floorTemp);
  const airDisplay = hasAir ? Number(room.airTemp!.toFixed(1)) : null;
  const floorDisplay = hasFloor ? Number(room.floorTemp!.toFixed(1)) : null;
  const floorPrimary = hasFloor && (!hasAir || floorDisplay! > airDisplay!);
  if (floorPrimary) {
    return { value: room.floorTemp!, label: "Floor temperature" };
  }
  return { value: hasAir ? room.airTemp! : null, label: "Air temperature" };
}

function createRoomCard(room: RoomState): HTMLElement {
  const card = document.createElement("article");
  card.className = "card room-card";
  card.dataset.room = room.id;

  const jogGradBase = `room-jog-cap-${++nextJogGradId}`;

  card.innerHTML = `
    <div class="card-head room-card-head">
      <div>
        <div class="room-title">
          <h3 class="mech-title" data-field="roomName" data-mech-text="${escapeHtml(room.name)}" aria-label="${escapeHtml(room.name)}">${renderMechTitleHtml(room.name)}</h3>
        </div>
      </div>
    </div>

    <div class="room-climate">
      <div class="temps-row lcd-screen">
        <div class="lcd-row">
          <div class="temp-box">
            <div class="lcd-digits is-slanted" data-field="airTemp" role="img" aria-label="Air temperature: unavailable">${renderLcdTempHtml(null)}</div>
          </div>
          <div class="lcd-indicators">
            <div class="lcd-heating" data-field="heating" data-state="unknown" role="img" aria-label="Heating: unavailable">${renderLcdHeatingHtml(null)}</div>
            <div class="lcd-presence" data-field="presence" data-state="unknown" role="img" aria-label="Mode: unavailable">${renderLcdPresenceHtml(null)}</div>
          </div>
        </div>
      </div>

      <div class="setpoint-box">
        <div class="setpoint-head">
          <span class="setpoint-icon" role="img" aria-label="Setpoint" data-tooltip="Setpoint">${renderSetpointIconSvg()}</span>
          <div class="setpoint-num"><span data-field="setpoint">—</span>°C</div>
        </div>
        <div class="seg-meter-wrap">
          <div class="seg-meter" data-field="segMeter" aria-hidden="true">${renderSegMeterCells(SEG_METER_COUNT)}</div>
          <input class="seg-meter-input" type="range" min="${TEMP_MIN}" max="${TEMP_MAX}" step="0.5" value="21" data-field="slider" aria-label="${escapeHtml(room.name)} temperature setpoint">
        </div>
      </div>
    </div>

    <div class="room-actions-row" role="group" aria-label="${escapeHtml(room.name)} controls">
      <div class="room-jog-well" role="group" aria-label="Adjust ${escapeHtml(room.name)} setpoint">
        <button class="room-jog-btn" data-action="step-down" type="button" aria-label="Decrease setpoint by 0.5">${renderJogTriangleSvg("down", `${jogGradBase}-d`)}</button>
        <button class="room-jog-btn" data-action="step-up" type="button" aria-label="Increase setpoint by 0.5">${renderJogTriangleSvg("up", `${jogGradBase}-u`)}</button>
      </div>
      <button class="room-mode-btn" data-action="mode-toggle" data-state="unknown" type="button" role="switch" aria-checked="false" aria-label="${escapeHtml(room.name)} Home or Away">${renderRoundModeSvg(`${jogGradBase}-m`)}</button>
    </div>
  `;

  card.querySelector('[data-action="mode-toggle"]')?.addEventListener("click", () => toggleRoomMode(room.id));
  card.querySelector('[data-action="step-down"]')?.addEventListener("click", () => stepSetpoint(room.id, -0.5));
  card.querySelector('[data-action="step-up"]')?.addEventListener("click", () => stepSetpoint(room.id, 0.5));

  const slider = card.querySelector<HTMLInputElement>('[data-field="slider"]');
  let releaseTimerId: ReturnType<typeof setTimeout> | null = null;
  let globalReleaseBound = false;
  const clearReleaseTimer = () => {
    if (releaseTimerId !== null) {
      clearTimeout(releaseTimerId);
      releaseTimerId = null;
    }
  };
  const unbindGlobalRelease = () => {
    if (!globalReleaseBound) return;
    globalReleaseBound = false;
    window.removeEventListener("pointerup", scheduleReleaseWithoutCommit);
    window.removeEventListener("pointercancel", releaseSliderWithoutCommit);
  };
  function releaseSliderWithoutCommit(): void {
    clearReleaseTimer();
    unbindGlobalRelease();
    if (!activeSliders.delete(room.id)) return;
    if (!pendingSetpoints.has(room.id)) {
      const latest = (getStateRef()?.rooms || []).find((r) => r.id === room.id);
      if (latest) {
        updateRoomCard(card, latest);
      }
    }
  }
  function scheduleReleaseWithoutCommit(): void {
    clearReleaseTimer();
    unbindGlobalRelease();
    // Defer past pointerup/touchend -> change so committed drags set pendingSetpoints first.
    releaseTimerId = setTimeout(releaseSliderWithoutCommit, 0);
  }
  const bindGlobalRelease = () => {
    if (globalReleaseBound) return;
    globalReleaseBound = true;
    window.addEventListener("pointerup", scheduleReleaseWithoutCommit, { passive: true });
    window.addEventListener("pointercancel", releaseSliderWithoutCommit, { passive: true });
  };
  if (slider) {
    slider.addEventListener("pointerdown", () => {
      clearReleaseTimer();
      cancelPendingSetpoint(room.id);
      activeSliders.add(room.id);
      bindGlobalRelease();
    });
    slider.addEventListener("touchstart", () => {
      clearReleaseTimer();
      cancelPendingSetpoint(room.id);
      activeSliders.add(room.id);
      bindGlobalRelease();
    }, { passive: true });
    slider.addEventListener("input", () => {
      clearReleaseTimer();
      activeSliders.add(room.id);
      const val = Number(slider.value);
      const spEl = card.querySelector('[data-field="setpoint"]');
      if (spEl) spEl.textContent = val.toFixed(1);
      updateSegMeter(card, val, card.classList.contains("heating-on"));
    });
    slider.addEventListener("change", () => {
      clearReleaseTimer();
      unbindGlobalRelease();
      const val = Number(slider.value);
      const reqId = ++nextSetpointReqId;
      cancelPendingSetpoint(room.id);
      pendingSetpoints.set(room.id, { value: val, timerId: null, reqId, committed: false });
      card.querySelector(".setpoint-num")?.classList.add("is-pending");
      activeSliders.delete(room.id);
      sendRoomSetpoint(room.id, val, reqId);
    });
    slider.addEventListener("pointerup", scheduleReleaseWithoutCommit);
    slider.addEventListener("pointercancel", releaseSliderWithoutCommit);
    slider.addEventListener("touchend", scheduleReleaseWithoutCommit, { passive: true });
    slider.addEventListener("touchcancel", releaseSliderWithoutCommit, { passive: true });
    slider.addEventListener("blur", releaseSliderWithoutCommit);
  }

  return card;
}

function updateRoomCard(card: Element, room: RoomState): void {
  updateMechTitle(card.querySelector('[data-field="roomName"]'), room.name);

  const isHeating = room.heating === true;
  card.classList.toggle("heating-on", isHeating);
  card.classList.toggle("room-away", room.home === false);

  renderRoomModeButton(card.querySelector('[data-action="mode-toggle"]'), room.home);
  updateLcdHeating(card.querySelector('[data-field="heating"]'), room.heating);
  updateLcdPresence(card.querySelector('[data-field="presence"]'), room.home);

  const primaryTemp = resolvePrimaryRoomTemp(room);
  updateLcdTemp(card.querySelector('[data-field="airTemp"]'), primaryTemp.value, primaryTemp.label);

  const pending = pendingSetpoints.get(room.id);
  if (pending?.committed && typeof room.setpoint === "number" && Math.abs(room.setpoint - pending.value) < 0.05) {
    cancelPendingSetpoint(room.id);
  }

  if (!activeSliders.has(room.id) && !pendingSetpoints.has(room.id)) {
    const spEl = card.querySelector('[data-field="setpoint"]');
    if (spEl) spEl.textContent = fmtTemp(room.setpoint);
    card.querySelector(".setpoint-num")?.classList.remove("is-pending");
    if (typeof room.setpoint === "number") {
      const clamped = Math.min(TEMP_MAX, Math.max(TEMP_MIN, room.setpoint));
      const slider = card.querySelector<HTMLInputElement>('[data-field="slider"]');
      if (slider) slider.value = String(clamped);
      updateSegMeter(card, clamped, isHeating);
    } else {
      updateSegMeter(card, null, isHeating);
    }
  } else {
    const meterVal = pending?.value ?? Number(card.querySelector<HTMLInputElement>('[data-field="slider"]')?.value);
    updateSegMeter(card, meterVal, isHeating);
  }
}

function toggleRoomMode(roomId: string): Promise<void> {
  const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
  return sendRoomMode(roomId, room?.home !== true);
}

async function sendRoomMode(roomId: string, home: boolean): Promise<void> {
  if (roomModeInFlight.has(roomId)) return;
  const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
  if (room?.home === home) return;
  roomModeInFlight.add(roomId);
  try {
    await apiPost<RoomModeResponse>(`/api/rooms/${encodeURIComponent(roomId)}/mode`, { home });
    toast(`${roomId} set to ${home ? "Home" : "Away"}`);
  } catch (e) {
    toast(errorMessage(e), "err");
  } finally {
    roomModeInFlight.delete(roomId);
  }
}

function cancelPendingSetpoint(roomId: string): void {
  const entry = pendingSetpoints.get(roomId);
  if (entry) {
    if (entry.timerId != null) clearTimeout(entry.timerId);
    pendingSetpoints.delete(roomId);
  }
  const card = findRoomCard(roomId);
  card?.querySelector(".setpoint-num")?.classList.remove("is-pending");
}

async function sendRoomSetpoint(roomId: string, value: number, reqId: number): Promise<void> {
  const rounded = Math.round(value * 10) / 10;
  let succeeded = false;
  try {
    await apiPost<RoomSetpointResponse>(`/api/rooms/${encodeURIComponent(roomId)}/setpoint`, { value: rounded });
    succeeded = true;
    toast(`${roomId} setpoint -> ${rounded.toFixed(1)} °C`);
  } catch (e) {
    toast(errorMessage(e), "err");
    // Re-sync displayed setpoint from latest known state on failure
    const room = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
    const card = findRoomCard(roomId);
    const cur = pendingSetpoints.get(roomId);
    if (card && room && (!cur || cur.reqId === reqId)) {
      const spEl = card.querySelector('[data-field="setpoint"]');
      if (spEl) spEl.textContent = fmtTemp(room.setpoint);
      if (typeof room.setpoint === "number") {
        const clamped = Math.min(TEMP_MAX, Math.max(TEMP_MIN, room.setpoint));
        const slider = card.querySelector<HTMLInputElement>('[data-field="slider"]');
        if (slider) slider.value = String(clamped);
        updateSegMeter(card, clamped, room.heating === true);
      }
    }
  } finally {
    const entry = pendingSetpoints.get(roomId);
    if (entry && entry.reqId === reqId) {
      if (succeeded) {
        // Hold briefly until SSE confirms the committed setpoint so an in-flight older SSE snapshot doesn't flicker.
        entry.committed = true;
        entry.timerId = setTimeout(() => {
          const cur = pendingSetpoints.get(roomId);
          if (cur && cur.reqId === reqId) {
            cancelPendingSetpoint(roomId);
            const latest = (getStateRef()?.rooms || []).find((r) => r.id === roomId);
            const card = findRoomCard(roomId);
            if (card && latest) updateRoomCard(card, latest);
          }
        }, COMMIT_GRACE_MS);
      } else {
        cancelPendingSetpoint(roomId);
      }
    }
  }
}

function stepSetpoint(roomId: string, delta: number): void {
  const state = getStateRef();
  if (!state) return;
  const room = (state.rooms || []).find((r) => r.id === roomId);
  const existing = pendingSetpoints.get(roomId);
  const current = existing
    ? existing.value
    : (typeof room?.setpoint === "number" ? room.setpoint : 21.0);
  const next = Math.min(TEMP_MAX, Math.max(TEMP_MIN, Math.round((current + delta) * 2) / 2));

  if (existing && existing.timerId != null) {
    clearTimeout(existing.timerId);
  }

  const card = findRoomCard(roomId);
  if (card) {
    const spEl = card.querySelector('[data-field="setpoint"]');
    if (spEl) spEl.textContent = next.toFixed(1);
    card.querySelector(".setpoint-num")?.classList.add("is-pending");
    const slider = card.querySelector<HTMLInputElement>('[data-field="slider"]');
    if (slider) slider.value = String(next);
    updateSegMeter(card, next, card.classList.contains("heating-on"));
  }

  const reqId = ++nextSetpointReqId;
  const timerId = setTimeout(() => {
    const cur = pendingSetpoints.get(roomId);
    if (!cur || cur.reqId !== reqId) return;
    cur.timerId = null;
    sendRoomSetpoint(roomId, cur.value, reqId);
  }, STEPPER_DEBOUNCE_MS);
  pendingSetpoints.set(roomId, { value: next, timerId, reqId });
}

export function initRoomCards(getState: () => AppState | null): void {
  getStateRef = getState;
}

export function renderRooms(rooms: readonly RoomState[]): void {
  const grid = $("rooms-grid");
  if (!grid) return;
  for (const room of rooms) {
    let card = grid.querySelector(`[data-room="${escapeSelectorVal(room.id)}"]`);
    if (!card) {
      card = createRoomCard(room);
      grid.appendChild(card);
    }
    updateRoomCard(card, room);
  }
}
