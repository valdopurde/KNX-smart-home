import { apiPost, mergeStatePatch } from "./core/api.js";
import { $, initThemeAndTabs, setPill, toast } from "./core/dom.js";
import { initMechTitles } from "./core/mech-font.js";
import { createSseLifecycle } from "./core/sse-lifecycle.js";
import { setApartmentTimeZone } from "./core/time.js";
import { initFloatingTooltips } from "./core/tooltips.js";
import { initTouchScrollGuard } from "./core/touch-guard.js";
import { initUiUpdateModal } from "./core/ui-update.js";
import { initRoomCards, renderRooms } from "./dashboard/room-cards.js";
import { initVentilation, renderApartment } from "./dashboard/ventilation.js";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChartFromState } from "./schedule/schedule-chart.js";
import { applyRoomTempLogEvent, mergeStateRoomTempLog } from "./schedule/schedule-data.js";
import { initSettings, renderSettings } from "./views/settings.js";
import { initTimers, renderTimersFromState } from "./timers/timers.js";
import { renderGatewayInfo } from "./views/gateway-info.js";
import { initBusMonitor, refreshLogsIfActive, setLogsTabActive, setPageVisible } from "./views/bus-monitor.js";

let state = null;
let roomTempLogCursor = null;
let pendingRoomTempLogUpdates = [];
let stateVersion = 0;
const getState = () => state;

function setConnBadge(el, label, ok) {
  if (!el) return;
  el.className = `pill ${ok ? "pill-ok" : "pill-err"} conn-pill-desktop`;
  el.textContent = "";
  const name = document.createElement("span");
  name.className = "conn-name";
  name.textContent = `${label}:`;
  const val = document.createElement("span");
  val.className = "conn-val";
  val.textContent = ok ? "OK" : "ERR";
  el.appendChild(name);
  el.appendChild(val);
}

function updateConnectionBadges() {
  const lost = sse.isLost();
  const baos = state?.connections?.baosRest || {};
  const tunnel = state?.connections?.knxTunnel || {};
  const vallox = state?.connections?.vallox || {};
  const shelly = state?.connections?.shelly || {};
  const baosOk = !lost && Boolean(baos.connected);
  const knxOk = !lost && Boolean(tunnel.connected);
  const valloxOk = !lost && Boolean(vallox.connected);
  const shellyOk = !lost && Boolean(shelly.connected);
  const allOk = baosOk && knxOk && valloxOk && shellyOk;
  setConnBadge($("badge-baos"), "BAOS", baosOk);
  setConnBadge($("badge-knx"), "KNX", knxOk);
  setConnBadge($("badge-vallox"), "VALLOX", valloxOk);
  if ($("badge-shelly")) {
    setConnBadge($("badge-shelly"), "SHELLY", shellyOk);
  }
  const mobileBadge = $("badge-conn-mobile");
  if (mobileBadge) {
    setPill(mobileBadge, (allOk ? "pill-ok" : "pill-err") + " conn-dot-mobile", "", { withDot: true });
    const summary = `BAOS: ${baosOk ? "OK" : "Offline"} · KNX: ${knxOk ? "OK" : "Offline"} · Vallox: ${valloxOk ? "OK" : "Offline"} · Shelly: ${shellyOk ? "OK" : "Offline"}`;
    mobileBadge.title = summary;
    mobileBadge.setAttribute("aria-label", summary);
  }
}

function renderState(nextState) {
  stateVersion++;
  let mergedState = nextState;
  if (nextState) {
    const { roomTempLog, cursor } = mergeStateRoomTempLog(
      state?.roomTempLog, roomTempLogCursor, nextState, pendingRoomTempLogUpdates
    );
    roomTempLogCursor = cursor;
    if (nextState.roomTempLog !== roomTempLog || nextState.roomTempLogDelta !== undefined) {
      mergedState = { ...nextState, roomTempLog };
      delete mergedState.roomTempLogDelta;
    }
  }
  pendingRoomTempLogUpdates = [];
  state = mergedState;
  const baos = mergedState.connections?.baosRest || {};
  const tunnel = mergedState.connections?.knxTunnel || {};
  const vallox = mergedState.connections?.vallox || {};
  const shelly = mergedState.connections?.shelly || {};
  const co2 = mergedState.connections?.co2 || {};
  const server = mergedState.server || {};

  if (server.timeZone) {
    setApartmentTimeZone(server.timeZone);
  }
  uiUpdate.checkServerUiHash(server.uiHash);
  $("badge-demo").classList.toggle("hidden", mergedState.mode !== "demo");
  updateConnectionBadges();

  renderApartment(mergedState.apartment || {}, vallox, mergedState.mode, co2);
  renderRooms(mergedState.rooms || []);
  renderScheduleChartFromState(mergedState);
  renderTimersFromState(mergedState);
  renderSettings(
    vallox,
    mergedState.apartment?.co2Auto || {},
    mergedState.apartment?.fireplaceAuto || {},
    mergedState.apartment?.vacationMode || {},
    mergedState.apartment?.heatingFinetune || {}
  );
  renderGatewayInfo(baos, tunnel, vallox, shelly, server, co2);
}

function applyStatePatch(patch) {
  if (!state || !patch) return;
  const prevTz = state.server?.timeZone;
  const { state: nextState, changed } = mergeStatePatch(state, patch);
  stateVersion++;
  state = nextState;

  const baos = nextState.connections?.baosRest || {};
  const tunnel = nextState.connections?.knxTunnel || {};
  const vallox = nextState.connections?.vallox || {};
  const shelly = nextState.connections?.shelly || {};
  const co2 = nextState.connections?.co2 || {};
  const server = nextState.server || {};
  const tzChanged = Boolean(changed.server && server.timeZone && server.timeZone !== prevTz);

  if (changed.server) {
    if (server.timeZone) {
      setApartmentTimeZone(server.timeZone);
    }
    uiUpdate.checkServerUiHash(server.uiHash);
  }
  if (changed.connKnx || changed.connVallox) {
    updateConnectionBadges();
  }
  if (changed.apartment || changed.connVallox || changed.connCo2) {
    renderApartment(nextState.apartment || {}, vallox, nextState.mode, co2);
  }
  if (changed.rooms) {
    renderRooms(nextState.rooms || []);
  }
  if (changed.rooms || changed.timers || changed.apartment || changed.connVallox || tzChanged) {
    renderScheduleChartFromState(nextState);
  }
  if (changed.timers || changed.rooms || changed.apartment || tzChanged) {
    renderTimersFromState(nextState);
  }
  if (changed.apartment || changed.connVallox) {
    renderSettings(
      vallox,
      nextState.apartment?.co2Auto || {},
      nextState.apartment?.fireplaceAuto || {},
      nextState.apartment?.vacationMode || {},
      nextState.apartment?.heatingFinetune || {}
    );
  }
  if (changed.connections || changed.server) {
    renderGatewayInfo(baos, tunnel, vallox, shelly, server, co2);
  }
}

const sse = createSseLifecycle({
  getState,
  getStateVersion: () => stateVersion,
  getRoomTempLogCursor: () => (
    roomTempLogCursor && Array.isArray(state?.roomTempLog) ? roomTempLogCursor : null
  ),
  onConnectionChange: updateConnectionBadges,
  onState: renderState,
  onStatePatch: applyStatePatch,
  onRoomTempLog(data) {
    if (state) {
      const { roomTempLog, cursor } = applyRoomTempLogEvent(
        state.roomTempLog || [], roomTempLogCursor, data
      );
      roomTempLogCursor = cursor;
      if (roomTempLog !== state.roomTempLog) {
        state = { ...state, roomTempLog };
        renderScheduleChartFromState(state);
      }
    } else {
      pendingRoomTempLogUpdates.push(data);
    }
  },
  onInitialLoadError(err) {
    toast("Failed to load initial state: " + err.message, "err");
  },
  onWake({ beforeRender = false } = {}) {
    invalidateScheduleChart();
    if (!beforeRender && state) {
      renderScheduleChartFromState(state);
      renderTimersFromState(state);
    }
  },
  onVisibilityChange: setPageVisible
});

initTouchScrollGuard();
const uiUpdate = initUiUpdateModal({
  onBeforeReload: () => sse.stop({ notifyServer: true })
});
initThemeAndTabs({
  onTabChange(tabName) {
    setLogsTabActive(tabName === "bus");
    if (tabName === "timers" && state) {
      renderTimersFromState(state);
    }
  }
});
initFloatingTooltips();
initMechTitles();
initVentilation(getState);
initRoomCards(getState);
initScheduleChart(getState);
initSettings(getState, (updatedValloxFields) => {
  if (!state?.connections?.vallox) return;
  const mergedVallox = { ...state.connections.vallox, ...updatedValloxFields };
  state = {
    ...state,
    connections: {
      ...state.connections,
      vallox: mergedVallox
    }
  };
  renderApartment(state.apartment || {}, mergedVallox, state.mode, state.connections?.co2);
  renderSettings(
    mergedVallox,
    state.apartment?.co2Auto || {},
    state.apartment?.fireplaceAuto || {},
    state.apartment?.vacationMode || {},
    state.apartment?.heatingFinetune || {}
  );
  renderGatewayInfo(
    state.connections.baosRest || {},
    state.connections.knxTunnel || {},
    mergedVallox,
    state.connections.shelly || {},
    state.server || {},
    state.connections.co2 || {}
  );
}, (updatedCo2Auto) => {
  if (!state) return;
  const nextApartment = {
    ...(state.apartment || {}),
    co2Auto: updatedCo2Auto
  };
  state = {
    ...state,
    apartment: nextApartment
  };
  renderApartment(nextApartment, state.connections?.vallox, state.mode);
  renderSettings(
    state.connections?.vallox || {},
    updatedCo2Auto,
    nextApartment.fireplaceAuto || {},
    nextApartment.vacationMode || {},
    nextApartment.heatingFinetune || {}
  );
}, (updatedFireplaceAuto) => {
  if (!state) return;
  const nextApartment = {
    ...(state.apartment || {}),
    fireplaceAuto: updatedFireplaceAuto
  };
  state = {
    ...state,
    apartment: nextApartment
  };
  renderSettings(
    state.connections?.vallox || {},
    nextApartment.co2Auto || {},
    updatedFireplaceAuto,
    nextApartment.vacationMode || {},
    nextApartment.heatingFinetune || {}
  );
}, (updatedVacationMode) => {
  if (!state) return;
  const nextApartment = {
    ...(state.apartment || {}),
    vacationMode: updatedVacationMode
  };
  state = {
    ...state,
    apartment: nextApartment
  };
  renderApartment(nextApartment, state.connections?.vallox, state.mode, state.connections?.co2);
  renderSettings(
    state.connections?.vallox || {},
    nextApartment.co2Auto || {},
    nextApartment.fireplaceAuto || {},
    updatedVacationMode,
    nextApartment.heatingFinetune || {}
  );
}, (updatedHeatingFinetune) => {
  if (!state) return;
  const nextApartment = {
    ...(state.apartment || {}),
    heatingFinetune: updatedHeatingFinetune
  };
  state = {
    ...state,
    apartment: nextApartment
  };
  renderApartment(nextApartment, state.connections?.vallox, state.mode, state.connections?.co2);
  renderScheduleChartFromState(state);
  renderTimersFromState(state);
  renderSettings(
    state.connections?.vallox || {},
    nextApartment.co2Auto || {},
    nextApartment.fireplaceAuto || {},
    nextApartment.vacationMode || {},
    updatedHeatingFinetune
  );
});
initTimers(getState);
initBusMonitor();

const refreshBtn = $("btn-refresh");
refreshBtn.addEventListener("click", async () => {
  if (refreshBtn.disabled) return;
  refreshBtn.disabled = true;
  try {
    await apiPost("/api/ga/read", {});
    refreshLogsIfActive();
    toast("Refreshing all data…");
  } catch (e) {
    toast(e.message, "err");
  } finally {
    refreshBtn.disabled = false;
  }
});

setInterval(() => {
  if (state && document.visibilityState !== "hidden") {
    renderScheduleChartFromState(state);
    renderTimersFromState(state);
  }
}, 60000);

sse.start();
