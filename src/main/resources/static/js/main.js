import { apiPost } from "./core/api.js";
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
import { applyRoomTempLogUpdate } from "./schedule/schedule-data.js";
import { initSettings, renderSettings } from "./views/settings.js";
import { initTimers, renderTimersFromState } from "./timers/timers.js";
import { renderGatewayInfo } from "./views/gateway-info.js";
import { initBusMonitor, refreshLogsIfActive, setLogsTabActive, setPageVisible } from "./views/bus-monitor.js";

let state = null;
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
  if (nextState && nextState.roomTempLog === undefined) {
    let baseLog = state?.roomTempLog || [];
    for (const pending of pendingRoomTempLogUpdates) {
      baseLog = applyRoomTempLogUpdate(baseLog, pending);
    }
    if (baseLog.length > 0 || state?.roomTempLog) {
      mergedState = { ...nextState, roomTempLog: baseLog };
    }
  } else if (nextState && Array.isArray(nextState.roomTempLog) && pendingRoomTempLogUpdates.length > 0) {
    let mergedLog = nextState.roomTempLog;
    for (const pending of pendingRoomTempLogUpdates) {
      mergedLog = applyRoomTempLogUpdate(mergedLog, pending);
    }
    mergedState = { ...nextState, roomTempLog: mergedLog };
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

const sse = createSseLifecycle({
  getState,
  getStateVersion: () => stateVersion,
  onConnectionChange: updateConnectionBadges,
  onState: renderState,
  onRoomTempLog(data) {
    if (state) {
      const nextLog = applyRoomTempLogUpdate(state.roomTempLog || [], data);
      if (nextLog !== state.roomTempLog) {
        state = { ...state, roomTempLog: nextLog };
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
