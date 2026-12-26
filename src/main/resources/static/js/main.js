import { apiPost } from "./core/api.js";
import { $, initThemeAndTabs, setPill, toast } from "./core/dom.js";
import { initMechTitles } from "./core/mech-font.js";
import { createSseLifecycle } from "./core/sse-lifecycle.js";
import { createStore } from "./core/store.js";
import { setApartmentTimeZone } from "./core/time.js";
import { initFloatingTooltips } from "./core/tooltips.js";
import { initTouchScrollGuard } from "./core/touch-guard.js";
import { initUiUpdateModal } from "./core/ui-update.js";
import { initRoomCards, renderRooms } from "./dashboard/room-cards.js";
import { initVentilation, renderApartment } from "./dashboard/ventilation.js";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChartFromState } from "./schedule/schedule-chart.js";
import { applyRoomTempLogEvent, mergeStateRoomTempLog } from "./schedule/schedule-data.js";
import { initSettings, renderSettings } from "./settings/settings.js";
import { initTimers, renderTimersFromState } from "./timers/timers.js";
import { renderGatewayInfo } from "./views/gateway-info.js";
import { initBusMonitor, refreshLogsIfActive, setLogsTabActive, setPageVisible } from "./views/bus-monitor.js";

const store = createStore();
let roomTempLogCursor = null;
let pendingRoomTempLogUpdates = [];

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
  const state = store.getState();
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

function handleFullState(nextState) {
  let mergedState = nextState;
  if (nextState) {
    const { roomTempLog, cursor } = mergeStateRoomTempLog(
      store.getState()?.roomTempLog, roomTempLogCursor, nextState, pendingRoomTempLogUpdates
    );
    roomTempLogCursor = cursor;
    if (nextState.roomTempLog !== roomTempLog || nextState.roomTempLogDelta !== undefined) {
      mergedState = { ...nextState, roomTempLog };
      delete mergedState.roomTempLogDelta;
    }
  }
  pendingRoomTempLogUpdates = [];
  store.setState(mergedState);
}

const sse = createSseLifecycle({
  getState: store.getState,
  getStateVersion: store.getVersion,
  getRoomTempLogCursor: () => (
    roomTempLogCursor && Array.isArray(store.getState()?.roomTempLog) ? roomTempLogCursor : null
  ),
  onConnectionChange: updateConnectionBadges,
  onState: handleFullState,
  onStatePatch: (patch) => store.patchState(patch),
  onRoomTempLog(data) {
    const current = store.getState();
    if (current) {
      const { roomTempLog, cursor } = applyRoomTempLogEvent(
        current.roomTempLog || [], roomTempLogCursor, data
      );
      roomTempLogCursor = cursor;
      if (roomTempLog !== current.roomTempLog) {
        store.update((prev) => ({ ...prev, roomTempLog }), ["roomTempLog"]);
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
    const current = store.getState();
    if (!beforeRender && current) {
      renderScheduleChartFromState(current);
      renderTimersFromState(current);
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
    const current = store.getState();
    if (tabName === "timers" && current) {
      renderTimersFromState(current);
    }
  }
});
initFloatingTooltips();
initMechTitles();

// Register server subscriber first so apartment timezone is updated before views render.
store.subscribe(["server"], (state) => {
  const server = state.server || {};
  if (server.timeZone) {
    setApartmentTimeZone(server.timeZone);
  }
  uiUpdate.checkServerUiHash(server.uiHash);
});
store.subscribe(["mode"], (state) => {
  $("badge-demo").classList.toggle("hidden", state.mode !== "demo");
});
store.subscribe(["connKnx", "connVallox"], () => updateConnectionBadges());
store.subscribe(["apartment", "connVallox", "connCo2"], (state) => {
  renderApartment(
    state.apartment || {},
    state.connections?.vallox || {},
    state.mode,
    state.connections?.co2 || {}
  );
});
store.subscribe(["rooms"], (state) => renderRooms(state.rooms || []));
store.subscribe(["rooms", "timers", "apartment", "connVallox", "roomTempLog", "tz"], (state) => {
  renderScheduleChartFromState(state);
});
store.subscribe(["timers", "rooms", "apartment", "tz"], (state) => {
  renderTimersFromState(state);
});
store.subscribe(["apartment", "connVallox"], (state) => {
  renderSettings(
    state.connections?.vallox || {},
    state.apartment?.co2Auto || {},
    state.apartment?.fireplaceAuto || {},
    state.apartment?.vacationMode || {},
    state.apartment?.heatingFinetune || {}
  );
});
store.subscribe(["connections", "server"], (state) => {
  const conn = state.connections || {};
  renderGatewayInfo(
    conn.baosRest || {},
    conn.knxTunnel || {},
    conn.vallox || {},
    conn.shelly || {},
    state.server || {},
    conn.co2 || {}
  );
});

initVentilation(store.getState);
initRoomCards(store.getState);
initScheduleChart(store.getState);
initSettings(store);
initTimers(store.getState);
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
  const current = store.getState();
  if (current && document.visibilityState !== "hidden") {
    renderScheduleChartFromState(current);
    renderTimersFromState(current);
  }
}, 60000);

sse.start();
