import { apiPost } from "./core/api.ts";
import { $, errorMessage, initThemeAndTabs, setPill, toast } from "./core/dom.ts";
import { initMechTitles } from "./core/mech-font.ts";
import { createSseLifecycle } from "./core/sse-lifecycle.ts";
import { createStore } from "./core/store.ts";
import { setApartmentTimeZone } from "./core/time.ts";
import { initFloatingTooltips } from "./core/tooltips.ts";
import { initTouchScrollGuard } from "./core/touch-guard.ts";
import { initUiUpdateModal } from "./core/ui-update.ts";
import { initRoomCards, renderRooms } from "./dashboard/room-cards.ts";
import { initVentilation, renderApartment } from "./dashboard/ventilation.ts";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChartFromState } from "./schedule/schedule-chart.ts";
import { applyRoomTempLogEvent, mergeStateRoomTempLog } from "./schedule/schedule-data.ts";
import { initSettings, renderSettings } from "./settings/settings.ts";
import { initTimers, renderTimersFromState } from "./timers/timers.ts";
import { renderGatewayInfo } from "./views/gateway-info.ts";
import { initBusMonitor, refreshLogsIfActive, setLogsTabActive, setPageVisible } from "./views/bus-monitor.ts";

const scheduleRenderFlush = typeof requestAnimationFrame === "function"
  ? (flush: () => void) => {
    requestAnimationFrame(flush);
  }
  : (flush: () => void) => {
    queueMicrotask(flush);
  };

const store = createStore(null, { scheduleFlush: scheduleRenderFlush });
let roomTempLogCursor: RoomTempLogCursor | null = null;
let pendingRoomTempLogUpdates: RoomTempLogEvent[] = [];

function setConnBadge(el: HTMLElement | null, label: string, ok: boolean): void {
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

function updateConnectionBadges(): void {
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

function handleFullState(nextState: AppState): void {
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
    toast("Failed to load initial state: " + errorMessage(err), "err");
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
  $("badge-demo")?.classList.toggle("hidden", state.mode !== "demo");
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

const refreshBtn = $<HTMLButtonElement>("btn-refresh");
refreshBtn?.addEventListener("click", async () => {
  if (refreshBtn.disabled) return;
  refreshBtn.disabled = true;
  void sse.checkConnection();
  try {
    await apiPost<GaReadResponse>("/api/ga/read", {});
    refreshLogsIfActive();
    toast("Refreshing all data…");
  } catch (e) {
    toast(errorMessage(e), "err");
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

if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("/sw.js", { scope: "/" }).catch(() => {
    // Expected on non-secure origins without a browser secure-origin override
  });
}
